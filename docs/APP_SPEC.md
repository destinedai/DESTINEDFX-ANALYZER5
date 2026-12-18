# DestinedFX App Spec

## Bottom navigation

Exactly three tabs, in this order:

1. `ANALYZER`
2. `BOT`
3. `TRADE REVIEW`

There is no Home tab, no Brokers tab, and no Settings tab in the bottom bar.
Settings is one small gear inside the Bot tab. It opens only:

- Bridge URL
- Send test notification
- App version
- Logout

## Analyzer

- Broker selector changes the analyzer broker and reloads the feed.
- Symbol selector changes the symbol and reloads candles.
- Refresh / Reconnect retries the Bridge and reports LIVE or the exact error.
- If the feed is empty for more than 10 seconds, show one exact reason:
  - `Bridge offline`
  - `Terminal not running`
  - `No secret for <BROKER> <MODE>`
- Never show a bare `WAITING` forever.

## Bot

- Broker select: FBS, Deriv, HFM, Exness, XS. Changing it changes the server list.
- Demo / Real toggle changes the mode and loads only that mode's secret.
- Server is selected from real broker servers, not free text.
- `LOGIN` calls the Bridge and verifies against the real MT5 terminal.
  - While running: `Verifying...`
  - On success: dashboard
  - On failure: exact error and stay on the login form
- Dashboard after login shows: Broker, mode, login, server, equity, balance.
- Bot status: `STOPPED` or `RUNNING`.
- `START` arms the bot, status becomes `RUNNING`, and the button becomes `STOP`.
- `STOP` stops the bot, status becomes `STOPPED`.
- `CONTINUE` resumes a paused bot.
- `SWITCH ACCOUNT` / `LOGOUT` returns to login and clears the session.
- `START` never places a trade by itself. A trade must be confirmed in Trade Review.

## Trade Review

- Rows show Symbol, Buy/Sell, Entry, SL, TP1, TP2, R:R, Time, Result.
- Result filters are exactly `ALL`, `OPEN`, `CLOSED`, and they filter the rows.
- Tapping a row opens the detail dialog.
- Empty state: `No trades yet. Start Bot in Bot tab.`
- No fake trades and no Lorem ipsum.

## Notifications

- The app posts real Android notifications for bot start, stop, trade opened, trade closed, and test.
- Tapping a notification opens the Bot tab.
- The Bot gear has `SEND TEST NOTIFICATION` so the owner can prove delivery.
- Notification text is English only; no Codespaces wording and no Lorem ipsum.

## Release

- Version `1.0.33`.
- GitHub Actions builds `assembleRelease`, never `assembleDebug`.
- Release asset name must not contain `debug`.
- The SHA printed to the owner must be read from the GitHub asset after download.

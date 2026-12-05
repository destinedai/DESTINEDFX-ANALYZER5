# DestinedFX - Real-Device Acceptance Checklist (REAL broker only)

This app has no simulated bridge, test mode, fake balance or fake trade. Every number below must come
from YOUR broker. If a step shows something your broker did not report, mark it FAILED.

Prerequisites: the DestinedFX MT5 host (Windows/Codespaces worker + `DestinedFXTraderEA.mq5`) is paired
and online, and you have a real broker DEMO account and (optionally) a real broker REAL account.

| # | Step | Expected | Tick |
|---|------|----------|------|
| 1 | Install the Debug or Release APK from the latest green `Build Android APK` run. | App opens on the Analyzer tab with the DestinedFX candlestick icon. | [ ] |
| 2 | Bot tab -> Manage Accounts -> `+` -> type 2 letters of your broker (e.g. `De`). | List filters instantly; "Manual / Custom server" is always available. | [ ] |
| 3 | Type your DEMO account number (paste with spaces is fine), MT5 trading password, server (e.g. `Deriv-Demo`). Do NOT tap DEMO/REAL first. | LOGIN button is enabled immediately. No "save server first", no "pick mode first", no email/password-strength popup. | [ ] |
| 4 | Tap LOGIN. | Progress text shows each stage; Verified in under ~5 s when host is warm (first wake of a sleeping host can take longer and shows "Still waking"). | [ ] |
| 5 | Check Balance / Equity / Free margin. | Exactly match the MT5 app for the same account. | [ ] |
| 6 | Bell (top-right) -> Notifications. | Entry `Login attempt: Broker X Server Y Login ****1234 - Result: SUCCESS in N.Ns - Balance ...`. | [ ] |
| 7 | Log out, log in again with a WRONG password. | Error: `Broker says: Invalid password - Use the MT5 TRADING (master) password...` plus FAILED audit entry. No generic "Invalid account". | [ ] |
| 8 | Log in with a DEMO account but pick the REAL server. | Error names the server mismatch and tells you which to switch; nothing blocks retry. | [ ] |
| 9 | Bot tab -> Trade -> green START AUTO BOT. | Only works when logged in. Log shows scanning; skips show reasons. | [ ] |
| 10 | Wait for a signal >= 75% confidence. | A REAL trade appears in your MT5 app with the same ticket, SL and TP. | [ ] |
| 11 | Wait for TP/SL close (or close conditions). | MT5 history shows the close; Trade Review TODAY lists it with the same ticket and P/L; balance changes by the same amount. | [ ] |
| 12 | Press red STOP AUTO BOT. | Bot stops; no new orders reach MT5. | [ ] |
| 13 | Trade Review with no trades today. | Shows "No trades today" - nothing invented. | [ ] |
| 14 | Repeat steps 3-6 with your REAL account. | Logs in straight; REAL balance shown; DEMO and REAL never mixed. | [ ] |

Record device model, Android version, broker, server and result for each run below.

| Date | Device / Android | Broker / Server | Steps passed | Notes |
|------|------------------|-----------------|--------------|-------|
|      |                  |                 |              |       |

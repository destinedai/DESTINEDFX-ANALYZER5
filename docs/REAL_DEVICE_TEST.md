# DestinedFX - Real-Device Acceptance Checklist (REAL broker only)

This app has no simulated bridge, test mode, fake balance or fake trade. Every number below must come
from YOUR broker. If a step shows something your broker did not report, mark it FAILED.

## Send me evidence in 4 steps (copy/paste, no adb needed)

1. **Install Release APK v1.0.16 OVER your old version (upgrade test).** Do NOT uninstall first. Download `DestinedFX-1.0.16-release.apk` from https://github.com/destinedai/DESTINEDFX-ANALYZER5/releases/tag/v1.0.16 (the `.sha256` file next to it must match) and open it on the phone (allow "unknown sources").
   - If your old install was a production-signed Release APK, Android must say **Update**, and your saved accounts must still be there.
   - If your old install was a Debug APK, Android shows "App not installed / conflicts with existing package". That is expected because debug and release keys differ. Uninstall the Debug APK once, then install the Release APK.
   *Screenshots that prove it:* (a) the Android "Do you want to update this app?" prompt, (b) the home screen showing the DestinedFX candlestick icon with the app open on the Analyzer tab, (c) Manage Accounts still listing your saved accounts.

**Broker list = 4 only:** Deriv, Exness, FBS, HFM, in that order, plus **Manual / Custom Server** (free text for any other broker). Typing `OANDA` or `XM` shows "Not supported - Use Deriv / Exness / FBS / HFM or Manual Custom Server".
Servers: Deriv `Deriv-Demo`, `Deriv-Demo-02`, `Deriv-Server`, `Deriv-Real` · Exness `Exness-MT5Trial`, `Exness-MT5Demo`, `Exness-MT5Real`, `Exness-Real` · FBS `FBS-Demo`, `FBS-Real` · HFM `HFM-Demo`, `HFM-Real`.

5. **Analyzer price check.** Analyzer tab with no MT5 login -> screenshot the XAUUSD Bid/Ask next to the MT5 app showing XAUUSD at the same moment. Repeat after logging in (prices now come from LIVE MT5).
6. **Network drop.** While logged in, turn on Airplane mode for 20s and then turn it off. *Screenshots that prove it:* (a) Balance area showing "MT5 is not connected" while the Analyzer chart keeps showing the last public Biquote price, (b) the bell list showing Disconnected and then Reconnected, (c) Balance back to the broker value.
2. **Login DEMO.** Bot tab -> Manage Accounts -> `+` -> pick broker -> DEMO server -> account number + MT5 trading password -> LOGIN. Then scroll Bot tab to **JOURNAL · MEASUREMENTS** -> tap **Copy Login Log** -> paste into chat.
   *Screenshot that proves it:* Bot dashboard showing Balance/Equity next to the MT5 app showing the same numbers for the same account.
3. **Login REAL.** Same as step 2 with your REAL server -> **Copy Login Log** -> paste.
   *Screenshot that proves it:* same pair of screenshots, REAL toggle selected; DEMO numbers must not appear.
4. **One real trade.** Bot tab -> green **START AUTO BOT** -> wait until one trade opens and closes (TP/SL). Then tap **Copy All** in the Journal and paste. It must contain `[BOT] Bot decision: ...` lines and `[MATCH] Trade Review P/L X - Balance change Y - Match? YES`.
   *Screenshots that prove it:* (a) MT5 app History showing the ticket, (b) Trade Review TODAY showing the same ticket and P/L, (c) the bell notification list showing OPENED and CLOSED for that ticket.

Also paste the `[SPEED] Cold start`, `Warm start`, `Tab switch`, `Chart load` lines (they are in the same **Copy All** output). Those are the only real phone numbers; CI cannot measure them.

Prerequisites: the DestinedFX MT5 host (Windows/Codespaces worker + `DestinedFXTraderEA.mq5`) is paired
and online, and you have a real broker DEMO account and (optionally) a real broker REAL account.

| # | Step | Expected | Tick |
|---|------|----------|------|
| 1 | Install the Debug or Release APK from the latest green `Build Android APK` run. | App opens on the Analyzer tab with the DestinedFX candlestick icon. | [ ] |
| 2 | Bot tab -> Manage Accounts -> `+` -> type 2 letters of your broker (e.g. `De`). | List shows ONLY Deriv, Exness, FBS, HFM and filters instantly; "Manual / Custom server" is always available; `XM` shows "Not supported". | [ ] |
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

## Measurement journal (send this to prove MEASURED)

Every measurement is written to the in-app Journal (Bot tab -> bottom card **JOURNAL · MEASUREMENTS**) and to Logcat tag `DFX_PERF` (`adb logcat -s DFX_PERF`). Red lines are over budget or failed; green lines passed.

| # | Do this | Journal line to screenshot / copy | Budget |
|---|---------|-----------------------------------|--------|
| M1 | Force-stop app, open it. | `[SPEED] Cold start (process -> first frame) took X.XXs` | < 2.0s |
| M2 | Home, reopen app. | `[SPEED] Warm start (resume -> frame) took X.XXs` | < 1.0s |
| M3 | Tap Analyzer -> Bot -> Trade Review. | `[SPEED] Tab switch -> <tab> took X.XXs` | < 0.5s |
| M4 | Analyzer chart, change symbol/timeframe. | `[SPEED] Chart load <SYMBOL> <TF> took X.XXs` | < 2.0s |
| M5 | Log in DEMO, then REAL. | `[LOGIN] Login attempt: Broker X Server Y Login ****1234 - Started .. - Finished .. - Took X.XXs - Result: SUCCESS - Balance ... fetched in X.XXs` | Login < 5s |
| M6 | Log in with wrong password. | `[LOGIN] ... Result: FAILED: Broker reason [...] - Fix [...]` | n/a |
| M7 | Tap **Copy Login Log**, paste into chat. | All LOGIN lines with timings. | n/a |
| M8 | START AUTO BOT, wait 60s with app closed. | Notification "Background test PASSED" + `[BACKGROUND] Bot is running in background - service alive 60.xxs after start` | 60s |
| M9 | Let the EA decide across pairs. | `[BOT] Bot decision: <profile> <SYMBOL> <TF> Uptrend -> BUY / Downtrend -> SELL / Sideways -> WAIT` (mix proves not biased) | n/a |
| M10 | After a trade closes. | `[MATCH] Trade Review P/L X - Balance change Y - Match? YES` | YES |
| M11 | Tap **Copy All**, paste into chat. | Whole journal. | n/a |

Record device model, Android version, broker, server and result for each run below.

| Date | Device / Android | Broker / Server | Steps passed | Notes |
|------|------------------|-----------------|--------------|-------|
|      |                  |                 |              |       |

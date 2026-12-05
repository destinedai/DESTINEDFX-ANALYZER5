# DestinedFX real-device acceptance checklist

Takes about 2 minutes on your own phone. Tick each box; if a step fails, note what you saw.

The same flow is proven automatically by `AutoBotAcceptanceTest`
(`app/src/sharedTest/java/com/destinedfx/core/autobot/`), which CI runs on the JVM and on an
API 34 emulator (job: *Auto-bot acceptance on API 34 emulator (blocking)*).

- [ ] **1. Install APK** - Download the Debug APK artifact from the latest green
  GitHub Actions run, install it, and open the app. It must open straight to the **Analyzer** tab,
  with the DestinedFX candlestick icon on the home screen.
- [ ] **2. Login Demo** - Bot tab -> Manage Accounts -> **+** -> type `de` (Deriv appears within 1s) ->
  pick `Deriv-Demo` -> enter your **account number** (not email) and **trading password**
  (not the Trader's Hub password). The balance must appear within 5s and match the broker.
  A wrong password must say *"Wrong password - use your MT5 trading password..."*.
- [ ] **3. START in SIMULATED** - Bot tab -> Trade -> set bridge mode to **SIMULATED** -> press green
  **START AUTO BOT**. The button turns red **STOP AUTO BOT** and a notification says
  *"Auto Bot STARTED - Scanning 17 pairs"*. "Pair Scanning Now" rotates and "Last scan" counts up.
- [ ] **4. See 1 trade open and close** - Within a few minutes, the log shows
  *"Bot OPENED BUY/SELL ... Ticket #..."* and later *"Bot CLOSED ... on TP/SL"*. A notification
  fires for each, and Trade Review (REAL/DEMO toggle on DEMO) shows the trade with P/L equal to
  the balance change. Press **STOP**.
- [ ] **5. Login Real + START** - Add your Real account (e.g. `Deriv-Server`), switch the bridge to
  **LIVE**, and press **START**. Confirm the first opened ticket number matches what you see in
  the official MT5 app. Use the minimum lot. Press **STOP** when done.

Result: ______  Device/Android version: ______  Date: ______

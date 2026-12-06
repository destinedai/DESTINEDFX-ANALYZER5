# Branch status

- `main` (from `3768ea2` onward) is the source of truth. The Android APK builds from `main` only.
- `feat/self-hosted-linux-host-runtime` (`eb5b0d2`) is stale and diverged: main is 329 commits ahead,
  the branch is 81 commits ahead (merge base `5f895d6`). Its last build failed on Dec 1.
  **DO NOT MERGE BLINDLY. Do not rebase or cherry-pick it into main.**

## What the 81 branch commits contain

1. An earlier rewrite of the Analyzer on a server-side market engine and a BIQUOTE SignalR feed, plus a Yahoo REST fallback.
2. Analyzer confidence calibration (M15), a five-second analysis cache, and symbol aliases/asset classes.
3. An emergency kill switch, entry gates and per-symbol daily caps for the bot.
4. A "Paper" default bot mode and an older phone Analyzer/Bot UI redesign.
5. Management sign-in errors and self-hosted Linux host runtime work.

## Decision

The branch is NOT needed for the Android app. Main already ships the Biquote client (anonymous client,
managed bridge proxy, direct REST fallback, freshness checks, quote/candle separation), the Analyzer,
and the START/STOP Auto Bot with locked risk. The branch's "Paper" mode also conflicts with the
REAL DEMO / REAL LIVE-only rule. The branch is left in place as an archive. The owner decides whether to delete it.

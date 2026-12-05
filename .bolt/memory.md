# Project memory

## Product intent & audience

- Project: **DESTINEDFX-ANALYZER5** — a DestinedFX trading app (Android, Jetpack Compose, Kotlin) built via Bolt.
- GitHub repo: `destinedai/DESTINEDFX-ANALYZER5`; user pushes to `main`; a GitHub workflow builds APKs automatically on push.
- Core features: Analyzer, Watchlist, Trades (positions), Settings — Home screen was deliberately removed.
- User communicates tersely (e.g. "push"), expects direct execution; frustrated by blocked capabilities, values honesty about limits.

## Brand personality & voice

- Professional fintech/trading tone; assistant should be straightforward and candid about what it can/can't do.

## Visual design & UX direction

- Palette: charcoal background with emerald, coral, and gold accent colors (seen in `theme/Color.kt` and recolored charts/tabs).
- Top-level navigation: tabs/sections — Analyzer | Watchlist | Trades | Settings.
- Custom charting component: `ui/chart/TradingChartContainer.kt` with multi-timeframe (MTF) validation covered by tests.
- "Bot Workstation" concept exists (`SimplifiedBotWorkstation.kt`).
- Tests: navigation test + trading view/MTF validation tests should be kept in sync with UI changes.

## Decisions, constraints & rationale

- **Git is blocked** for the assistant in this environment; the sandbox is not connected to the repo — pushes must be done by the user or via Bolt's GitHub sync feature.
- Established workaround: list changed files, user copies + commits/pushes; or rely on Bolt's built-in GitHub sync (files saved on disk flow to repo on next sync).
- Assistant offers to fix any compile errors surfaced by the GitHub CI build.

## Open questions & assumptions

- Assume Bolt's GitHub sync will pick up on-disk file changes; unverified whether user's session has it connected.
- CI build outcome of the latest commit ("feat: perfect analyzer + execution + new UI") not yet confirmed — may surface compile errors needing fixes.
- Whether Home removal is final or a dashboard may return later.
# Forex rules gate — integration note

`bridge/forex_rules.py` is the unified, testable live-account risk gate.
It does not generate signals and does not duplicate `quantitative.py`
(ATR/structure), `market_brain.py` (regime/liquidity) or
`aplus_scanner.py` (ranking). Callers pass terminal-verified account
state, symbol specs and market state; `evaluate_trade()` returns one
fail-closed `Decision` with lot, risk, minimum safe amount/capital,
margin, reason codes, warnings and a plain-language explanation.

Defaults follow the locked forward-demo spec: 0.5% max risk, 1% daily
lock, cost_R <= 0.10, RR >= 2.0, news blackout 15 min, spread ratio
<= 1.5, max 2 open / max 1 correlated cluster, Plan C management
(partial 50% + breakeven only at +2R; the old aplus 1R breakeven is
superseded).

## Enforcement status (honest)

- Bridge image copies the module (`bridge/Dockerfile`).
- The MT5 EA is still the execution engine. Until the EA order path
  (or the bridge command gate in front of it) calls this gate with
  live terminal specs, this is a tested advisory gate, not EA-enforced.
- Wiring it as a forward-demo entry filter changes locked entry
  rules and restarts the forward-demo clock. That wiring needs
  Ezekiel's explicit re-approval; entries remain paused/fail-closed
  meanwhile. Same logic Demo/Live/all brokers; only account,
  endpoint and capital differ. No profit guarantee.

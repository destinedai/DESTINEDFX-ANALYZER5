# Macro bias/context + gate funnel audit (2026-12-29, lane A)

Base: `isolated-mask-broker` cd9c54f (+1975981 spread-gate removal, same day).
Scan-only/paused, NO TAG, no merge, no live trade, Analyzer frozen, Render
untouched. No gate threshold was lowered and no profitability is claimed.
Macro is **context/log + the existing bounded 3pt brainAdj**, not a new gate.

## What actually feeds the scanner/EA decision log (audited, live-verified)

| Input | Source (real) | Feeds | Live proof 2026-12-29 ~14:21 UTC, Deriv-Demo flat, STOPPED scan-only |
|---|---|---|---|
| Regime | EA `BrainRegime` H1 structure/EMA/ATR-pct/efficiency/CHoCH | score +2·conf if TRENDING/EXPANSION, Tier-B gate, ensemble eligibility, journal, scanner JSON | focus EURGBP `RANGING`, pattern INVERSE_HEAD_AND_SHOULDERS, AMD DISTRIBUTION |
| Session | EA `AplusSessionOk` London 08–12 / NY 13–17 GMT | hard gate in Scan + conditions 6pts | conditions 15/15 = session 6 + spread 5 + news 4 |
| News | MT5 calendar (file mode `FileModeNewsClear`, ±15m high-impact) + `BrainNewsInsight` | hard gate `NewsClear` in Scan/Place/POI-limit + conditions 4pts | `news_status CLEAR` all 17 symbols; "no high-impact EUR/GBP news in next 4h" |
| Currency strength / diff | EA `AplusStrength` H1/M15/M5 moves across FX universe | strength 20pts, diff>0 hard gate, macro diff part | EURGBP diff 1.55, strength 15.5/20, spreadRatio 1.25 (cur 7.0 / base 5.6 pts) |
| Macro (scored) | EA `BrainMacro`: DXY agreement if broker provides DXY/USD X/DX + strength-diff part, ×3pts brainAdj | ranking score only | label was `DXY:UNAVAILABLE gold/USD-inverse strength`, brain 2.3 = 3·(1.55/2) — see bugs |
| DXY | broker symbol only, never fabricated | macro part if present | UNAVAILABLE on Deriv-Demo (live) |
| Gold/USD-inverse | **was claimed in the label but never read** | nothing (bug) | now log-only context `macro_gold_24h_pct` + `macro_usd_strength` |
| Rates/yields | no terminal source | absent | not invented; stays absent until a real source is approved |
| Ensemble votes | EA `BrainEnsemble` strategy voters | hard gate (conflict = WAIT) | votes 0/0 at snapshot (no trigger) |

Bridge mirrors: `bridge/market_brain.py` (regime/macro/tier/ensemble math,
test-only, no production caller), `bridge/aplus_scanner.py` (ranking
constants), `bridge/forex_rules.py` + `forex_gate.py` (opening gate).
Known definition drift (not changed here): forex_rules session windows
(london 7–12, overlap 12–16, ny 16–21:55 UTC) differ from EA session
(08–12/13–17 GMT) and EA killzone (07–09/13:30–15:30/18–20 GMT). One
canonical session definition should be pre-registered before forward demo.

## Proven bugs fixed (no threshold/score-weight change)

1. **Macro mislabel + silent double-count**: label said
   "gold/USD-inverse strength" while the only scored part was
   `clamp(diff/2)` — the same diff already scoring strength 20pts.
   Now the label/JSON carry real numbers
   (`macro=0.78 diff=1.55 usdStr=+x.xx gold24h=+y.yy%`), gold 24h move
   (resolved XAUUSD/GOLD from the terminal universe) and USD strength
   are log-only context, and scoring gold requires a pre-registered test.
2. **Flat DXY read as bearish** (`mv>0?1:-1`): now bias 0 = neutral 0.5.
3. **Non-USD pairs forced macro 0** when DXY exists (EURGBP usdSide=0):
   now renormalizes (`DXY:n/a-nonUSD`). No live score change on Deriv
   (DXY unavailable there); bridge mirror fixed identically + tests.
4. **Stale cross-symbol POI in scanner JSON**: live focus EURGBP
   reported `poi_price 1.43806` (another symbol's POI; `g_poi*` is
   overwritten by each top-3 evaluation). JSON now reports
   `poi_price` only when `poi_symbol == focus_symbol`, plus
   `poi_symbol`, `macro_score`, `macro_usd_strength`,
   `macro_gold_24h_pct` (null if unavailable), `macro_dxy_bias` (null
   if unavailable). `BRAIN_SCAN` Experts-log lines carry the numeric
   macro label per symbol.
5. Deployed EA on destiny still runs the pre-1975981 build
   (`trigger_awaited: "SMC/ICT spread too wide vs candle range"` live):
   code fix exists, **redeploy/recompile still owed** — not done here
   (scan-only/paused; bundle with the owed EA redeploy).

`bridge/gate_funnel.py` (new, analysis-only) makes funnel counts
testable: first-fail / independent-fail / sole-blocker / pass, absent
gate ≠ clear.

## Gate funnel — archived Deriv MT5 data, current gates

119,700 session M5 evaluations, 15 symbols, 2026-09-01..12-24,
London/NY weekdays, typical live spreads measured 2026-12-29.
Trigger = EA `FindSmcIctSetup` order. News/ensemble not in archive →
UNAVAILABLE, never assumed. Base score is a floor (pattern/macro/
regime adj + news pts omitted).

| Gate | First-fail | Indep-fail | Sole-blocker |
|---|---|---|---|
| swing | 67 (0.06%) | 67/119700 (0.1%) | 0 |
| bos_choch | 30,982 (25.88%) | 25.9% | 0 |
| poi_retest | 41,755 (34.88%) | 47.1% | 842 |
| discount_premium | 35,813 (29.92%) | 80.0% | 204 |
| sweep_or_wick | 828 (0.69%) | 3.7% | 1 |
| structure | 4,150 (3.47%) | 29.9% | 573 |
| homma_not_opposite | 2,070 (1.73%) | 24.1% | 806 |
| homma_wyckoff_confirm | 14 (0.01%) | 9.4% | 10 |
| range_playbook | 1 | 3.4% | 0 |
| confluence_score | 10 | 13.8% | 2 |
| quote_setup_valid | 0 | 0.2% | 0 |
| rr_draw_2R | 2,518 (2.10%) | 91.5% | 2,518 |
| **PASS all trigger** | **1,492 (1.25%)** | | |

Sole-blocker examples (real values): poi_retest AUDUSD 2026-09-02
10:45Z score 15/12 drawR 2.66 cost_R 0.088 entry 0.71279 SL 0.71199
TP 0.71490; structure AUDUSD 2026-09-04 14:15Z score 16 drawR 2.58
cost_R 0.065; homma_not_opposite AUDUSD 2026-09-03 10:45Z score 14
drawR 3.11 cost_R 0.131; rr_draw_2R AUDUSD 2026-09-04 10:25Z drawR
1.72 cost_R 0.230 (correctly blocked: draw <2R and cost >0.10R).

Post-trigger gates on the 1,492 trigger passes:

| Gate | Pass |
|---|---|
| HTF direction = trigger dir AND quality ≥0.75 | 79/1492 (5.3%) — q≥0.75 alone 240 (16%, same as all-hours 16%), bias-match alone 423 (28%) |
| diff > 0 | 513 (34.4%) |
| tier ≥70 (base floor + trigger/POI 40) | 509 (34.1%) |
| tier ≥80 (floor) | 180 (12.1%) |
| cost_R ≤0.10 | 750 (50.3%) |
| **ALL of HTF + diff + tier≥70 + cost_R** | **23/1492 (1.5%) = 23/119,700 evals (0.019%)**, before news/ensemble/spread-ratio live checks |
| ALL with tier≥80 | 22 |

Macro on trigger passes: scored macro median 0.000 (diff ≤0 on most
reversal triggers), USD strength median +0.39, gold 24h median
−0.35%, gold/USD-inverse agreement 865/1492 (58% — barely above
coin-flip; do not score it without a pre-registered test).
DXY UNAVAILABLE in archive and live on Deriv-Demo.

## Reading (no blind lowering)

- The binding constraint is **design tension, not a bug**: the trigger
  is a sweep+CHoCH reversal, the HTF gate demands H4/H1 continuation
  alignment (q≥0.75 + same direction). Only 28% of trigger passes even
  point the HTF way. That, plus POI-retest (34.9% first-fail) and
  discount/premium (29.9%), explains 0 all-gate setups in 125 live
  polls despite trigger scores ≥70 in 51.1% / ≥80 in 31.9% of polls
  (score ≠ all-gate pass).
- rr_draw_2R sole-blocks 2,518 evals — that is the locked 2R rule
  working, not over-filtering to remove.
- Any change (HTF quality, reversal-vs-continuation routing, POI
  window) is a new pre-registered hypothesis on untouched/forward
  data and restarts the forward clock. Nothing here changes Tier
  A80/B70, spreadRatio 1.5, or cost_R 0.10.

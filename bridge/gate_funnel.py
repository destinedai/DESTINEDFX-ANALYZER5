"""Gate-funnel accounting for the A+ scanner (log/analysis only).

Counts, per gate in EA evaluation order: sequential first-fail,
independent fail (of evaluations where the gate was definable),
sole-blocker (every other definable gate passed) and full passes.
This module never authorizes or blocks a trade; it exists so funnel
claims ("gate X is over-filtering") are testable numbers with real
example values instead of impressions. Thresholds live in the EA /
aplus_scanner / forex_rules and are not changed here.
"""
from __future__ import annotations
from collections import Counter

# EA FindSmcIctSetup order (current code; the redundant spread-vs-M5-ATR
# gate was removed in 1975981, locked spreadRatio<=1.5 + cost_R<=0.10
# remain in Scan/Place/forex-gate).
TRIGGER_GATES = (
    "swing", "bos_choch", "poi_retest", "discount_premium",
    "sweep_or_wick", "structure", "homma_not_opposite",
    "homma_wyckoff_confirm", "range_playbook", "confluence_score",
    "quote_setup_valid", "rr_draw_2R",
)
# Post-trigger Scan gates, in order. News/ensemble are definable only
# with live calendar/vote data; archive replays must mark them absent
# (omit the key) rather than assume clear.
POST_GATES = (
    "session", "htf_dir_q>=0.75", "diff>0", "spread_ratio<=1.5",
    "news_clear", "ensemble", "tier>=70", "cost_r<=0.10",
)


def funnel(evaluations, gates=TRIGGER_GATES, max_examples=1):
    """evaluations: iterable of dicts gate->bool (absent = not definable,
    e.g. no BOS so POI undefined) optionally with ``_example`` payload.
    Returns counts + first sole-blocker example per gate."""
    total = 0
    first_fail, indep_fail, indep_n, sole = Counter(), Counter(), Counter(), Counter()
    examples = {}
    passes = 0
    for ev in evaluations:
        total += 1
        fails = []
        for gate in gates:
            if gate not in ev:
                break  # later gates undefined once an early gate is absent
            indep_n[gate] += 1
            if not ev[gate]:
                indep_fail[gate] += 1
                fails.append(gate)
        complete = all(g in ev for g in gates)
        if complete and not fails:
            passes += 1
        elif fails:
            first_fail[fails[0]] += 1
            if complete and len(fails) == 1:
                sole[fails[0]] += 1
                bucket = examples.setdefault(fails[0], [])
                if len(bucket) < max_examples and "_example" in ev:
                    bucket.append(ev["_example"])
    return {
        "total": total, "passes": passes,
        "pass_rate": round(passes / total, 6) if total else 0.0,
        "gates": {g: {
            "first_fail": first_fail[g],
            "first_fail_pct": round(100 * first_fail[g] / total, 2) if total else 0.0,
            "indep_fail": indep_fail[g], "indep_n": indep_n[g],
            "indep_fail_pct": round(100 * indep_fail[g] / indep_n[g], 1) if indep_n[g] else 0.0,
            "sole_blocker": sole[g],
            "sole_examples": examples.get(g, []),
        } for g in gates},
    }

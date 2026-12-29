"""Institutional Market Brain — pure-logic mirror of EA brain layer.

EA (mt5-ea/DestinedFXTraderEA.mq5) executes on live MT5 data; this module
mirrors regime/liquidity/AMD/pattern/macro/tier/ensemble/lifecycle/journal
math for off-terminal tests. Probability estimates only, never certainty.
MT5 tick volume is a proxy, never real interbank order flow.
"""
from __future__ import annotations
from dataclasses import dataclass, field
import math

TIER_A_MIN, TIER_B_MIN = 80.0, 70.0
TIER_A_RISK, TIER_B_RISK = 0.5, 0.25
FOCUS_SWITCH_POINTS = 5.0
COOLDOWN_M5_CANDLES = 1
LOSS_BLOCK_SECONDS = 3600
PARTIAL_PERCENT, PARTIAL_AT_R = 50.0, 2.0  # Plan C locked (was 1.0)
TIME_STOP_M5_CANDLES = 12  # 60 min without progress -> close/reduce rule
STRATEGIES = (
    # name, logic, timeframe, regimes, sessions
    ("smc-confluence-1.0.0", "SMC/ICT BOS/CHoCH+sweep+OB/FVG POI", "M5/M15", ("TRENDING","EXPANSION","REVERSAL-RISK"), ("London","New York")),
    ("ict-silver-bullet", "ICT killzone sweep+displacement+FVG", "M5", ("TRENDING","EXPANSION"), ("London","New York")),
    ("liquidity-stop-hunts", "Liquidity sweep/inducement reversal", "M5/M15", ("RANGING","REVERSAL-RISK","COMPRESSION"), ("London","New York")),
    ("trend-following", "HH/HL-LH/LL continuation POI retest", "M15/H1", ("TRENDING","EXPANSION"), ("London","New York")),
    ("supply-and-demand", "Fresh OB/supply-demand zone retest", "M15/H1", ("TRENDING","RANGING"), ("London","New York")),
    ("breakout-momentum", "Compression breakout + retest", "M5/M15", ("COMPRESSION","EXPANSION"), ("London","New York")),
    ("mean-reversion", "Range-edge premium/discount reversal", "M5/M15", ("RANGING",), ("London","New York")),
    ("wyckoff-schematics", "Wyckoff spring/upthrust SOS/SOW LPS/LPSY", "M5/M15", ("RANGING","REVERSAL-RISK","TRENDING"), ("London","New York")),
)

def classify_regime(structure: int, ema_slope_atr: float, atr_percentile: float,
                    efficiency: float, displacement_atr: float, choch: bool = False) -> dict:
    """Closed-candle regime. structure +1 HH/HL, -1 LH/LL, 0 mixed."""
    bias = structure if structure else (1 if ema_slope_atr > 0.05 else -1 if ema_slope_atr < -0.05 else 0)
    if choch and displacement_atr >= 0.8:
        regime, conf = "REVERSAL-RISK", 0.75
    elif atr_percentile >= 80 and displacement_atr >= 1.0:
        regime, conf = "EXPANSION", 0.8
    elif atr_percentile <= 25 and efficiency < 0.35:
        regime, conf = "COMPRESSION", 0.75
    elif structure and efficiency >= 0.45 and abs(ema_slope_atr) >= 0.03:
        regime, conf = "TRENDING", min(0.95, 0.55 + efficiency * 0.4)
    else:
        regime, conf = "RANGING", 0.65
    eligible = [s[0] for s in STRATEGIES if regime in s[3]]
    return {"regime": regime, "confidence": round(conf, 3), "bias": bias,
            "invalidation": "opposite BOS/CHoCH through last swing",
            "eligible_strategies": eligible}

def liquidity_map(price: float, highs: list[float], lows: list[float],
                  round_step: float = 0.0) -> dict:
    above = sorted([h for h in highs if h > price])
    below = sorted([l for l in lows if l < price], reverse=True)
    if round_step > 0:
        up = round(math.ceil(price / round_step) * round_step, 10)
        down = round(math.floor(price / round_step) * round_step, 10)
        if up > price: above.append(up)
        if down < price: below.append(down)
        above, below = sorted(set(above)), sorted(set(below), reverse=True)
    return {"nearest_above": above[0] if above else None,
            "nearest_below": below[0] if below else None,
            "buy_side": above, "sell_side": below}

def destination(price: float, bias: int, liq: dict, entry: float, sl: float,
                min_rr: float = 2.0) -> dict:
    dest = liq["nearest_above"] if bias > 0 else liq["nearest_below"] if bias < 0 else None
    risk = abs(entry - sl)
    rr = abs(dest - entry) / risk if dest and risk > 0 else 0.0
    return {"destination": dest, "rr": round(rr, 3), "tradable": bool(dest and rr >= min_rr)}

def amd_phase(hour_gmt: int, asia_range_atr: float, swept_asia: bool,
              displacement: bool) -> dict:
    if hour_gmt < 8:
        phase = "ACCUMULATION"
    elif hour_gmt < 12 and swept_asia and not displacement:
        phase = "MANIPULATION"
    elif 8 <= hour_gmt < 17 and displacement:
        phase = "DISTRIBUTION"
    elif hour_gmt < 12:
        phase = "MANIPULATION_WATCH"
    else:
        phase = "DISTRIBUTION_WATCH" if hour_gmt < 17 else "OFF_SESSION"
    return {"phase": phase, "killzone": (8 <= hour_gmt < 12) or (13 <= hour_gmt < 17),
            "asia_range_atr": asia_range_atr, "filter_only": True}

def detect_pattern(swing_highs: list[float], swing_lows: list[float],
                   atr: float) -> dict:
    """Measurable swing geometry; pattern alone never triggers."""
    none = {"type": "NONE", "direction": 0, "completion": 0.0, "boundary": None,
            "target": None, "invalidation": None, "quality": 0.0, "trap_penalty": 0.0}
    if len(swing_highs) < 2 or len(swing_lows) < 2 or atr <= 0:
        return none
    h, l = swing_highs[-3:], swing_lows[-3:]
    tol = 0.25 * atr
    height = max(h) - min(l)
    if height <= 0:
        return none
    def out(t, d, comp, boundary, target, inval, q):
        return {"type": t, "direction": d, "completion": comp, "boundary": boundary,
                "target": target, "invalidation": inval, "quality": q, "trap_penalty": 0.0}
    if len(h) >= 3 and h[1] > h[0] + tol and h[1] > h[2] + tol and abs(h[0] - h[2]) <= 2 * tol:
        neck = min(l[-2:]); return out("HEAD_AND_SHOULDERS", -1, 85.0, neck, neck - (h[1] - neck), h[1], 0.85)
    if len(l) >= 3 and l[1] < l[0] - tol and l[1] < l[2] - tol and abs(l[0] - l[2]) <= 2 * tol:
        neck = max(h[-2:]); return out("INVERSE_HEAD_AND_SHOULDERS", 1, 85.0, neck, neck + (neck - l[1]), l[1], 0.85)
    if abs(h[-1] - h[-2]) <= tol and l[-1] > l[-2] + tol:
        return out("DOUBLE_TOP", -1, 80.0, min(l[-2:]), min(l[-2:]) - height, max(h[-2:]), 0.8)
    if abs(l[-1] - l[-2]) <= tol and h[-1] < h[-2] - tol:
        return out("DOUBLE_BOTTOM", 1, 80.0, max(h[-2:]), max(h[-2:]) + height, min(l[-2:]), 0.8)
    flat_h, flat_l = abs(h[-1] - h[-2]) <= tol, abs(l[-1] - l[-2]) <= tol
    rising_l, falling_h = l[-1] > l[-2] + tol, h[-1] < h[-2] - tol
    if flat_h and rising_l:
        return out("ASCENDING_TRIANGLE", 1, 75.0, h[-1], h[-1] + height, l[-1], 0.75)
    if flat_l and falling_h:
        return out("DESCENDING_TRIANGLE", -1, 75.0, l[-1], l[-1] - height, h[-1], 0.75)
    if rising_l and falling_h:
        return out("SYMMETRICAL_TRIANGLE", 0, 70.0, (h[-1] + l[-1]) / 2, None, None, 0.7)
    if flat_h and flat_l:
        return out("RECTANGLE", 0, 65.0, h[-1], None, l[-1], 0.65)
    if h[-1] > h[-2] and l[-1] > l[-2] and (h[-1] - l[-1]) < (h[-2] - l[-2]) * 0.7:
        return out("BULL_FLAG", 1, 70.0, h[-1], h[-1] + height, l[-1], 0.7)
    if h[-1] < h[-2] and l[-1] < l[-2] and (h[-1] - l[-1]) < (h[-2] - l[-2]) * 0.7:
        return out("BEAR_FLAG", -1, 70.0, l[-1], l[-1] - height, h[-1], 0.7)
    if rising_l and h[-1] > h[-2]:
        return out("RISING_WEDGE", -1, 65.0, l[-1], l[-1] - height, h[-1], 0.65)
    if falling_h and l[-1] < l[-2]:
        return out("FALLING_WEDGE", 1, 65.0, h[-1], h[-1] + height, l[-1], 0.65)
    return none

def pattern_adjustment(pattern: dict, bias: int, dest_ok: bool,
                       breakout_into_liquidity: bool, swept_retested: bool) -> float:
    adj = 0.0
    if pattern["direction"] == bias and bias != 0 and dest_ok:
        adj += 5.0 * pattern["quality"]  # bonus only with HTF+destination agreement
    if breakout_into_liquidity and not swept_retested:
        adj -= 8.0  # trap penalty
    return adj

def macro_score(symbol: str, bias: int, dxy_bias: int | None,
                gold_move: float | None, usd_strength: float,
                strength_diff: float) -> dict:
    """Macro context mirror of EA BrainMacro. Unavailable modules report
    UNAVAILABLE and renormalize; never fabricate. Gold/USD-inverse is
    LOG-ONLY context (``gold_context``), not a scored part: scoring it
    needs a pre-registered test. The scored parts are DXY agreement
    (USD-leg pairs only; flat DXY is neutral) + strength diff, which
    bounded-double-counts the strength score (EA brainAdj cap 3pts).
    Rates/yields have no terminal source and stay absent."""
    parts, available = [], []
    usd_side = -1 if symbol[3:6] == "USD" else 1 if symbol[:3] == "USD" else 0
    if dxy_bias is None:
        available.append("DXY:UNAVAILABLE")
    elif usd_side == 0:
        available.append("DXY:n/a-nonUSD")  # renormalize, never forced 0
    else:
        parts.append(0.5 if dxy_bias == 0 else
                     1.0 if bias * usd_side * dxy_bias > 0 else 0.0)
        available.append("DXY")
    parts.append(max(0.0, min(1.0, strength_diff / 2.0)))
    available.append("STRENGTH")
    gold_context = None
    if gold_move is not None:
        gold_context = {"gold_24h_pct": gold_move,
                        "usd_strength": usd_strength,
                        "inverse_agree": (gold_move > 0) == (usd_strength < 0)}
    return {"score": round(sum(parts) / len(parts), 3) if parts else 0.0,
            "modules": available, "gold_context": gold_context,
            "dxy_bias": dxy_bias, "strength_diff": strength_diff}

def tier(score: float) -> str:
    return "A" if score >= TIER_A_MIN else "B" if score >= TIER_B_MIN else "WATCH"

def tier_gate(score: float, confirmations: dict, tier_b_used_today: int) -> dict:
    t = tier(score)
    if t == "A":
        return {"trade": True, "tier": t, "risk_percent": TIER_A_RISK, "reason": "Tier A"}
    if t == "B":
        needed = ("sweep", "bos_choch", "poi_retest", "regime_agreement", "destination_rr")
        missing = [k for k in needed if not confirmations.get(k)]
        if missing:
            return {"trade": False, "tier": t, "risk_percent": 0.0, "reason": "Tier B missing " + ",".join(missing)}
        if tier_b_used_today >= 1:
            return {"trade": False, "tier": t, "risk_percent": 0.0, "reason": "Tier B daily limit used"}
        return {"trade": True, "tier": t, "risk_percent": TIER_B_RISK, "reason": "Tier B all confirmations, half risk"}
    return {"trade": False, "tier": t, "risk_percent": 0.0, "reason": "Below 70: focus watch only, never force"}

def focus_pair(ranked: list[tuple[str, float]], current: str | None) -> str | None:
    if not ranked:
        return None
    best = max(ranked, key=lambda x: x[1])
    if current:
        cur = dict(ranked).get(current)
        if cur is not None and best[1] - cur < FOCUS_SWITCH_POINTS:
            return current
    return best[0]

def ensemble(votes: list[dict], journal_weights: dict | None = None) -> dict:
    """votes: strategy, vote(+1/-1/0), confidence, regime_suitability.
    Weighted by suitability x rolling performance x agreement; conflict=WAIT."""
    weights = journal_weights or {}
    buy = sell = 0.0; agree = 0
    for v in votes:
        w = v.get("regime_suitability", 0.5) * weights.get(v["strategy"], 1.0) * v.get("confidence", 0.5)
        if v["vote"] > 0: buy += w
        elif v["vote"] < 0: sell += w
    total = buy + sell
    if total <= 0:
        return {"decision": 0, "agreement": 0, "of": len(votes), "reason": "No eligible strategy votes: WAIT"}
    winner, loser = max(buy, sell), min(buy, sell)
    agree = sum(1 for v in votes if v["vote"] == (1 if buy > sell else -1))
    if loser / total >= 0.4:
        return {"decision": 0, "agreement": agree, "of": len(votes),
                "reason": "Strong ensemble conflict: WAIT", "buy_weight": round(buy,3), "sell_weight": round(sell,3)}
    return {"decision": 1 if buy > sell else -1, "agreement": agree, "of": len(votes),
            "reason": "Ensemble agreement", "buy_weight": round(buy,3), "sell_weight": round(sell,3)}

def lifecycle(profit_r: float, age_m5_candles: int, invalidated: bool,
              destination_reached: bool, opposite_choch: bool, stalled: bool,
              news_approaching: bool, session_ended: bool,
              partial_done: bool) -> dict:
    if invalidated:
        return {"action": "CLOSE", "reason": "Invalidation: structure/POI broken"}
    if destination_reached:
        return {"action": "CLOSE", "reason": "Destination liquidity reached"}
    if profit_r >= 1.2 and (opposite_choch or stalled):
        return {"action": "CLOSE", "reason": "Momentum exhaustion near target: protect profit"}
    if news_approaching and abs(profit_r) < 0.25:
        return {"action": "CLOSE", "reason": "News protection near breakeven"}
    if age_m5_candles >= TIME_STOP_M5_CANDLES and abs(profit_r) < 0.25:
        return {"action": "CLOSE", "reason": "Time stop: no progress in 12 M5 candles"}
    if session_ended and profit_r < 0.25:
        return {"action": "CLOSE", "reason": "Session end without progress"}
    if profit_r >= PARTIAL_AT_R and not partial_done:
        return {"action": "PARTIAL_BREAKEVEN", "percent": PARTIAL_PERCENT,
                "reason": "Plan C partial 50% at +2R + breakeven; never widen SL"}
    if profit_r >= 3.0:  # trail only >= +3R (forex_rules Plan C)
        return {"action": "TRAIL_M15_SWING", "reason": "Trail behind M15 swing structure"}
    return {"action": "HOLD", "reason": "Managing"}

def next_trade_gate(now: float, cooldown_until: float, symbol: str,
                    loss_block: dict, trades_today: int, losses_today: int,
                    daily_pnl_pct: float) -> dict:
    if now < cooldown_until:
        return {"trade": False, "reason": "Cooldown: 1 closed M5 candle + full rescan"}
    if loss_block.get(symbol, 0) > now:
        return {"trade": False, "reason": "Same symbol blocked 1 hour after loss"}
    if trades_today >= 3 or losses_today >= 2 or daily_pnl_pct <= -1.0:  # locked 1% daily lock
        return {"trade": False, "reason": "Daily guard stop"}
    return {"trade": True, "reason": "Rescan/re-rank complete, limits ok"}

@dataclass
class Journal:
    rows: list[dict] = field(default_factory=list)
    def record(self, **row): self.rows.append(row)
    def stats(self, key: str) -> dict:
        groups: dict[str, list[float]] = {}
        for r in self.rows:
            if r.get("outcome_r") is not None and r.get(key):
                groups.setdefault(str(r[key]), []).append(float(r["outcome_r"]))
        return {k: {"trades": len(v), "win_rate": round(sum(1 for x in v if x > 0)/len(v),3),
                    "expectancy_r": round(sum(v)/len(v),3)} for k, v in groups.items()}
    def weights(self, key: str = "strategy") -> dict:
        """Bounded weight from rolling last-30; losing combos disabled (0)."""
        out = {}
        names = {str(r[key]) for r in self.rows if r.get(key)}
        for name in names:
            vals = [float(r["outcome_r"]) for r in self.rows
                    if str(r.get(key)) == name and r.get("outcome_r") is not None][-30:]
            if len(vals) >= 10 and sum(vals) / len(vals) < 0:
                out[name] = 0.0  # auto-disabled until demo re-qualification
            elif vals:
                out[name] = round(max(0.5, min(1.5, 1.0 + sum(vals)/len(vals)*0.25)), 3)
            else:
                out[name] = 1.0
        return out
    def best(self, key: str) -> str:
        s = self.stats(key)
        return max(s, key=lambda k: s[k]["expectancy_r"]) if s else "UNAVAILABLE"

# --- 1.0.89 live pulse mirror: responsiveness without forcing trades ---
def graded_htf(h4_structure: int, h4_ema: int, h1_structure: int, h1_ema: int) -> dict:
    vote = 0.55 * (0.6 * h4_structure + 0.4 * h4_ema) + 0.45 * (0.6 * h1_structure + 0.4 * h1_ema)
    quality = min(1.0, abs(vote))
    bias = 1 if vote >= 0.25 else -1 if vote <= -0.25 else 0
    return {"bias": bias, "quality": round(quality, 3), "entry_grade": quality >= 0.75 and bias != 0}

def blended_strength_move(h1: float | None, m15: float | None, m5: float | None) -> float | None:
    parts = [(0.5, h1), (0.3, m15), (0.2, m5)]
    avail = [(w, v) for w, v in parts if v is not None]
    if not avail:
        return None
    return sum(w * v for w, v in avail) / sum(w for w, _ in avail)

def partial_trigger_points(why: str, setup: bool, direction_matches: bool) -> tuple[float, float]:
    """Structured partial credit (1.0.90): same-direction only, never for
    waiting states, pre-setup trigger+POI capped at 25."""
    if setup and direction_matches:
        return 25.0, 15.0
    if not direction_matches:
        return 0.0, 0.0
    if "waiting BOS" in why or "insufficient" in why or "stale" in why:
        return 0.0, 0.0
    trig = poi = 0.0
    if "BOS displacement" in why or "CHOCH displacement" in why: trig += 10
    if "liquidity-sweep" in why or "inducement" in why: trig += 7
    if "wick-rejection" in why: trig += 4
    if "waiting POI" in why: trig = max(trig, 15)
    if "FVG/CE-mitigation" in why: poi += 8
    elif "FVG" in why: poi += 4
    if "order-block retest" in why or "breaker" in why: poi += 8
    elif "order-block" in why: poi += 4
    if "waiting discount" not in why and (" discount" in why or " premium" in why): poi += 3
    trig, poi = min(25.0, trig), min(15.0, poi)
    if trig + poi > 25:
        k = 25.0 / (trig + poi); trig, poi = trig * k, poi * k
    return trig, poi

def live_pulse(homma_points: int, homma_opposite: bool, momentum_atr: float,
               tick_volume_ratio: float, body_atr_with_bias: float) -> dict:
    """Bounded +/-6 display adjustment. Never authorizes entry."""
    adj = -3.0 if homma_opposite else 2.5 * max(0, min(2, homma_points))
    adj += max(-2.5, min(2.5, momentum_atr * 1.2))
    if tick_volume_ratio >= 1.5 and body_atr_with_bias > 0.3:
        adj += 0.8  # tick-volume proxy only, not interbank order flow
    return {"pulse_adj": round(max(-6.0, min(6.0, adj)), 3), "authorizes_entry": False}

def cancel_reason(session_ok: bool, spread_ratio: float, news_window: bool,
                  htf_quality: float, closed_score: float, trigger_why: str) -> str:
    if not session_ok:
        return "outside London/New York session — insight only, no entry"
    if spread_ratio > 1.5:
        return "spread above 1.5x normal — entry cancelled until spread normalizes"
    if news_window:
        return "NEWS WINDOW — entries paused"
    if htf_quality < 0.75:
        return f"H4/H1 not aligned enough for entry (quality {htf_quality:.2f}/0.75) — watching, not forcing"
    if closed_score < TIER_B_MIN:
        return "closed score below 70 — no forced trade; waiting sweep + CHoCH + POI retest"
    return trigger_why

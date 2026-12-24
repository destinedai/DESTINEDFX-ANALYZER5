"""Calibration audit mirror (1.0.90): score components, spread units,
stateful trigger sequence, and 30-day bar replay over real MT5 history
exported by the EA (DestinedFX_replay.csv). Bar-based: spread from MT5 bar
spread field (points), no tick data claimed.
"""
from __future__ import annotations
import csv, math, statistics
from collections import defaultdict
from datetime import datetime, timezone

UNIVERSE = ("XAUUSD","EURUSD","GBPUSD","USDJPY","AUDUSD","USDCAD","NZDUSD","USDCHF","GBPJPY","EURJPY")
# GBPCHF excluded: not quoted and no history on Deriv-Demo (audit 2026-12-24).
WEIGHTS = {"htf":25.0,"strength":20.0,"trigger":25.0,"poi":15.0,"conditions":15.0}
BASE_CAP = 60.0  # base max 60 + trigger 25 + POI 15 = 100
TIER_A, TIER_B = 80.0, 70.0
SPREAD_MAX_RATIO = 1.5

def spread_points(bid: float, ask: float, point: float) -> float:
    """Current spread in POINTS. MT5 bar `spread` field is also points.
    Ratio is dimensionless; point size cancels (XAU .01, JPY .001, FX .00001).
    Pips = points/10 on 5/3-digit symbols — never mixed into the ratio."""
    return (ask - bid) / point if point > 0 else float("inf")

def session_bucket(hour_gmt: int) -> str:
    return "London" if 8 <= hour_gmt < 12 else "NewYork" if 13 <= hour_gmt < 17 else "Other"

def spread_baseline(bar_spreads_points: list[float]) -> float:
    """Rolling median (true median) of same-session bar spreads, points."""
    vals = sorted(v for v in bar_spreads_points if v > 0)
    return statistics.median(vals) if len(vals) >= 10 else 0.0

def spread_ratio(current_points: float, baseline_points: float) -> float:
    return current_points / baseline_points if baseline_points > 0 else 99.0

def components(htf_q: float, diff: float, trigger_pts: float, poi_pts: float,
               session_ok: bool, sr: float, news_clear: bool, brain_adj: float = 0.0) -> dict:
    cond = (6.0 if session_ok else 0.0) + (5.0 if sr <= 1.5 else 2.0 if sr <= 2.0 else 0.0) + (4.0 if news_clear else 0.0)
    c = {"htf": WEIGHTS["htf"]*max(0.0,min(1.0,htf_q)),
         "strength": WEIGHTS["strength"]*max(0.0,min(1.0,diff/2.0)) if diff > 0 else 0.0,
         "trigger": min(25.0, trigger_pts), "poi": min(15.0, poi_pts),
         "conditions": cond, "brain_adj": brain_adj}
    c["base"] = min(BASE_CAP, c["htf"]+c["strength"]+cond+brain_adj)
    if htf_q < 0.75: c["base"] = min(c["base"], 58.0)
    if diff <= 0: c["base"] = min(c["base"], 54.0)
    c["total"] = min(100.0, c["base"]+c["trigger"]+c["poi"])
    c["strength_gate_ok"] = diff > 0  # hard gate both tiers (1.0.90)
    return c

def partial_points(why: str, setup: bool, direction_matches: bool) -> tuple[float,float]:
    """Structured partial credit: same-direction only, never for waiting
    states, pre-setup trigger+POI capped at 25."""
    if setup and direction_matches: return 25.0, 15.0
    if not direction_matches: return 0.0, 0.0
    if "waiting BOS" in why or "insufficient" in why or "stale" in why: return 0.0, 0.0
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
    trig, poi = min(25.0,trig), min(15.0,poi)
    if trig+poi > 25:
        k = 25.0/(trig+poi); trig, poi = trig*k, poi*k
    return trig, poi

class TriggerState:
    """Stateful sequence IDLE -> SWEPT -> BOS -> POI_ARMED -> RETEST.
    Events must occur in order; armed window 18 M5 candles (90 min)."""
    ARM_WINDOW = 18
    def __init__(self): self.state="IDLE"; self.direction=0; self.armed_at=None; self.poi=None
    def event(self, kind: str, direction: int, bar_index: int, poi: float|None=None) -> str:
        if self.armed_at is not None and bar_index - self.armed_at > self.ARM_WINDOW:
            self.__init__()
        if kind == "sweep" and self.state in ("IDLE","SWEPT"):
            self.state, self.direction = "SWEPT", direction
        elif kind == "bos" and self.state == "SWEPT" and direction == self.direction:
            self.state, self.armed_at, self.poi = "POI_ARMED", bar_index, poi
        elif kind == "retest" and self.state == "POI_ARMED" and direction == self.direction:
            self.state = "RETEST_CONFIRMED"
        elif kind == "invalidate":
            self.__init__()
        return self.state

def poi_proximity(price: float, poi: float, atr: float) -> bool:
    return atr > 0 and abs(price-poi) <= 0.25*atr

def pending_limit_ok(bull: bool, price: float, bid: float, ask: float, sl: float, tp: float,
                     stops_points: float, point: float) -> dict:
    if bull and not (price < ask - stops_points*point and sl < price < tp):
        return {"ok": False, "reason": "buy limit must sit below ask beyond stops level, SL<price<TP"}
    if not bull and not (price > bid + stops_points*point and tp < price < sl):
        return {"ok": False, "reason": "sell limit must sit above bid beyond stops level, TP<price<SL"}
    rr = abs(tp-price)/abs(price-sl) if price != sl else 0
    return {"ok": rr >= 2.0, "rr": round(rr,3), "expiry_minutes": 45,
            "cancel_on": ["invalidation","news","session_end","expiry"]}

# ---------------- 30-day replay over exported MT5 bars ----------------
def load_bars(path: str) -> dict:
    bars = defaultdict(list)
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            bars[(row["symbol"], row["tf"])].append({
                "time": int(row["time"]), "open": float(row["open"]), "high": float(row["high"]),
                "low": float(row["low"]), "close": float(row["close"]),
                "spread": float(row["spread_points"]), "point": float(row["point"])})
    for k in bars: bars[k].sort(key=lambda b: b["time"])
    return bars

def _atr(bars, i, n=14):
    if i < n: return 0.0
    return sum(bars[j]["high"]-bars[j]["low"] for j in range(i-n+1, i+1))/n

def _swings(bars, i, look=40):
    sh = sl = psh = psl = 0.0
    for j in range(max(2,i-look), i-2):
        if bars[j]["high"]>bars[j-1]["high"] and bars[j]["high"]>bars[j-2]["high"] and bars[j]["high"]>bars[j+1]["high"] and bars[j]["high"]>bars[j+2]["high"]:
            psh, sh = sh, bars[j]["high"]
        if bars[j]["low"]<bars[j-1]["low"] and bars[j]["low"]<bars[j-2]["low"] and bars[j]["low"]<bars[j+1]["low"] and bars[j]["low"]<bars[j+2]["low"]:
            psl, sl = sl, bars[j]["low"]
    return sh, psh, sl, psl

def replay(bars_by_key: dict, days: int = 30, new_logic: bool = True) -> dict:
    """Replay scanner approximation on M5 bars, London+NY GMT sessions.
    Old logic: displacement<=6 bars, sweep<=12 any order, draw>=2.5R,
    substring partial credit. New: displacement<=18, sweep before BOS,
    draw>=2.0R, structured credit, session-median spread baseline.
    HTF/strength approximated from H1 structure/EMA sign + 24h move diff.
    Outcome: forward M5 bars to TP/SL, R after spread cost."""
    scores, triggers, outcomes = [], [], []
    tier_a = tier_b = 0
    cutoff = None
    all_m5 = [b for (s,t),v in bars_by_key.items() if t=="M5" for b in v]
    if all_m5:
        cutoff = max(b["time"] for b in all_m5) - days*86400
    for sym in UNIVERSE:
        m5 = bars_by_key.get((sym,"M5"),[])
        # session spread baselines (points)
        by_bucket = defaultdict(list)
        for b in m5:
            by_bucket[session_bucket(datetime.fromtimestamp(b["time"],timezone.utc).hour)].append(b["spread"])
        baseline = {k: spread_baseline(v) for k,v in by_bucket.items()}
        last_trigger_bar = -999
        for i in range(60, len(m5)-1):
            b = m5[i]
            if cutoff and b["time"] < cutoff: continue
            hour = datetime.fromtimestamp(b["time"],timezone.utc).hour
            if session_bucket(hour) == "Other": continue
            atr = _atr(m5, i)
            if atr <= 0: continue
            sh,psh,sl_,psl = _swings(m5, i)
            if not sh or not sl_: continue
            win = 18 if new_logic else 6
            disp = None
            for j in range(i, max(0,i-win), -1):
                body = abs(m5[j]["close"]-m5[j]["open"])
                if body < 0.7*atr: continue
                if m5[j]["close"]>m5[j]["open"] and m5[j]["close"]>sh+0.05*atr: disp=(j,True); break
                if m5[j]["close"]<m5[j]["open"] and m5[j]["close"]<sl_-0.05*atr: disp=(j,False); break
            sr = spread_ratio(b["spread"], baseline.get(session_bucket(hour),0))
            # base approximation: HTF 17-25, strength 10, conditions 15/10
            base = 42.0 + (5.0 if sr<=1.5 else 0.0)
            if not disp:
                why = "SMC/ICT waiting BOS/CHOCH displacement"
                t,p = partial_points(why, False, True) if new_logic else (8.0,0.0)
                scores.append(min(100.0, min(BASE_CAP,base)+t+p)); continue
            j,bull = disp
            sweep_win = range(j, max(0,j-36), -1) if new_logic else range(i, max(0,i-12), -1)
            sweep = any((m5[k]["low"]<sl_ and m5[k]["close"]>sl_) if bull else
                        (m5[k]["high"]>sh and m5[k]["close"]<sh) for k in sweep_win)
            range_hi = max(x["high"] for x in m5[i-40:i+1]); range_lo = min(x["low"] for x in m5[i-40:i+1])
            eq = (range_hi+range_lo)/2; mid = b["close"]
            pd_ok = mid < eq if bull else mid > eq
            poi_ok = abs(mid-eq) <= 0.5*atr
            inval = sl_ if bull else sh
            entry = mid; slp = inval - 0.18*atr if bull else inval + 0.18*atr
            tp = range_hi if bull else range_lo
            risk = abs(entry-slp); draw = abs(tp-entry)/risk if risk>0 else 0
            need_draw = 2.0 if new_logic else 2.5
            setup = bool(sweep and pd_ok and poi_ok and need_draw <= draw <= 4.0 and risk >= 0.4*atr and sr <= 1.5)
            why = ("SMC/ICT BOS displacement liquidity-sweep FVG order-block retest discount" if setup
                   else "SMC/ICT waiting POI retest BOS displacement liquidity-sweep FVG order-block discount")
            t,p = partial_points(why, setup, True)
            total = min(100.0, min(BASE_CAP,base)+t+p)
            scores.append(total)
            if setup and i-last_trigger_bar > 12:
                last_trigger_bar = i
                tier = "A" if total>=TIER_A else "B" if total>=TIER_B else "WATCH"
                if tier=="A": tier_a+=1
                elif tier=="B": tier_b+=1
                else: continue
                # forward outcome to TP/SL (max 96 M5 = 8h), spread cost in R
                spread_price = b["spread"]*b["point"]
                r_out = None
                for k in range(i+1, min(len(m5), i+97)):
                    if bull and m5[k]["low"] <= slp: r_out=-1.0; break
                    if bull and m5[k]["high"] >= tp: r_out=min(draw,2.0); break
                    if not bull and m5[k]["high"] >= slp: r_out=-1.0; break
                    if not bull and m5[k]["low"] <= tp: r_out=min(draw,2.0); break
                if r_out is None: r_out = ((m5[min(len(m5)-1,i+96)]["close"]-entry) if bull else (entry-m5[min(len(m5)-1,i+96)]["close"]))/risk if risk>0 else 0
                r_out -= spread_price/risk if risk>0 else 0
                outcomes.append(r_out)
                triggers.append({"symbol":sym,"time":b["time"],"tier":tier,"score":round(total,1),
                                 "direction":"BUY" if bull else "SELL","draw_r":round(draw,2),"outcome_r":round(r_out,3)})
    scores_sorted = sorted(scores)
    def pct(q): return round(scores_sorted[min(len(scores_sorted)-1,int(q*len(scores_sorted)))],1) if scores_sorted else 0
    wins = [r for r in outcomes if r>0]
    return {"logic":"new" if new_logic else "old","samples":len(scores),
            "score_median":pct(.5),"score_p75":pct(.75),"score_p90":pct(.9),"score_p95":pct(.95),
            "tier_a":tier_a,"tier_b":tier_b,"triggers":len(triggers),
            "triggers_per_day":round(len(triggers)/days,2) if days else 0,
            "win_rate":round(len(wins)/len(outcomes),3) if outcomes else None,
            "expectancy_r":round(sum(outcomes)/len(outcomes),3) if outcomes else None,
            "trigger_list":triggers[:50]}

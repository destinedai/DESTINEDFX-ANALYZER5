import calibration as c

def test_spread_units_no_factor10():
    # AUDUSD audit: bid .65182 ask .65189 digits5 point .00001 => 7 points = 0.7 pips
    assert abs(c.spread_points(0.65182,0.65189,0.00001)-7.0)<1e-6
    # USDJPY 161.952/161.961 point .001 => 9 points; XAU 3630.03/3630.19 point .01 => 16
    assert abs(c.spread_points(161.952,161.961,0.001)-9.0)<1e-6
    assert abs(c.spread_points(3630.03,3630.19,0.01)-16.0)<1e-6
    assert c.spread_baseline([10]*20)==10 and c.spread_ratio(15,10)==1.5
    assert c.spread_ratio(7,0)==99.0  # fail closed

def test_components_and_strength_gate():
    x=c.components(1.0,2.0,25,15,True,1.0,True)
    assert x["total"]==100.0 and x["strength_gate_ok"]
    y=c.components(1.0,0.0,25,15,True,1.0,True)
    assert not y["strength_gate_ok"]  # diff<=0 hard gate, no Tier A on HTF alone
    z=c.components(0.68,2.0,0,0,True,2.0,True,7.2)  # AUDUSD audit approx
    assert 50<z["total"]<60

def test_partial_no_waiting_credit():
    assert c.partial_points("SMC/ICT waiting BOS/CHOCH displacement",False,True)==(0.0,0.0)
    assert c.partial_points("BOS displacement liquidity-sweep",False,False)==(0.0,0.0)
    t,p=c.partial_points("waiting POI retest BOS displacement liquidity-sweep FVG order-block discount",False,True)
    assert t+p<=25.0 and t>0
    assert c.partial_points("setup",True,True)==(25.0,15.0)

def test_stateful_sequence_order():
    s=c.TriggerState()
    assert s.event("bos",1,0)=="IDLE"  # BOS before sweep does not arm
    assert s.event("sweep",1,1)=="SWEPT"
    assert s.event("bos",-1,2)=="SWEPT"  # opposite BOS ignored
    assert s.event("bos",1,3,poi=1.07)=="POI_ARMED"
    assert s.event("retest",1,20)=="RETEST_CONFIRMED"
    s2=c.TriggerState(); s2.event("sweep",1,0); s2.event("bos",1,1)
    assert s2.event("retest",1,100)=="IDLE"  # armed window expired

def test_pending_limit_and_proximity():
    assert c.poi_proximity(1.0701,1.0700,0.001)
    assert c.pending_limit_ok(True,1.0690,1.0700,1.0701,1.0680,1.0710,0,0.00001)["ok"]
    assert not c.pending_limit_ok(True,1.0702,1.0700,1.0701,1.0680,1.0710,0,0.00001)["ok"]

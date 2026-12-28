from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DASH = (ROOT / "app/src/main/java/com/example/ui/bot/BotTradingDashboard.kt").read_text(encoding="utf-8")
FLOW = (ROOT / "app/src/main/java/com/example/ui/bot/Mt5AccountFlow.kt").read_text(encoding="utf-8")
WORK = (ROOT / "app/src/main/java/com/example/ui/SimplifiedBotWorkstation.kt").read_text(encoding="utf-8")
CATALOG = (ROOT / "app/src/main/java/com/example/data/broker/Mt5ServerCatalog.kt").read_text(encoding="utf-8")


def test_chart_tab_draws_real_broker_candles_not_price_only():
    assert "snapshot.brokerCandles" in DASH
    assert "BotCandleChart(ui, position)" in DASH
    assert 'testTag("bot_chart_canvas")' in DASH
    assert "Waiting for closed MT5 candles" in DASH


def test_start_feedback_is_immediate_and_ack_polled():
    assert 'pendingAction = action' in DASH
    assert '"STARTING…"' in DASH
    assert "waiting for it to confirm RUNNING" in WORK


def test_live_confirm_reachable_with_bridge_phrase_demo_unaffected():
    assert 'BOT_LIVE_CONFIRM_PHRASE = "CONFIRM REAL TRADE"' in DASH
    assert "botStartNeedsLiveConfirm(selectedMode, ui.account.mode, ui.account.liveAuthorized)" in DASH
    assert "client.liveChallenge()" in WORK
    assert "isExactLiveTypedConfirmation(typedConfirmation, challenge.typedConfirmation)" in WORK
    assert "client.authorizeLiveSession(challenge.challengeId, typedConfirmation)" in WORK


def test_broker_nits_exness_default_and_fbs_blocked():
    assert 'return "Exness-MT5Trial10"' in CATALOG
    assert "Mt5ServerCatalog.defaultLabel(brand, loginMode)" in FLOW
    # No broker is submit-blocked (FBS included): every picker broker gets
    # the same in-app sign-in form; the old NOT SUPPORTED block is gone.
    assert "mt5BrokerSubmitBlocked" not in FLOW
    assert '"NOT SUPPORTED YET"' not in FLOW

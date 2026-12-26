"""Discovery registry must never expose a full MT5 login publicly."""
import time

import discovery


def _row(login):
    return {
        "url": "https://example.invalid",
        "broker": "DERIV",
        "mode": "DEMO",
        "login": login,
        "server": "Deriv-Demo",
        "connected": True,
        "trade_allowed": True,
        "heartbeat": "",
        "last_seen_epoch": time.time(),
    }


def test_public_row_masks_login_by_default():
    public = discovery._public_row("b1", _row("123456789"))
    assert public["login"] == "***789"
    assert "123456789" not in str(public)


def test_mask_login_edge_cases():
    assert discovery._mask_login("") == ""
    assert discovery._mask_login(None) == ""
    assert discovery._mask_login("12") == "***"
    assert discovery._mask_login("1234") == "***234"


def test_session_claim_path_keeps_real_login_for_identity():
    # discovery_claim passes mask_login=False so the app can verify the
    # exact account; only the public registry rows are masked.
    public = discovery._public_row("b1", _row("123456789"), mask_login=False)
    assert public["login"] == "123456789"

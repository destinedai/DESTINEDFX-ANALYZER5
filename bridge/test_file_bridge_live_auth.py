"""File-bridge LIVE START/RESUME/opening-order server authorization.

Regression: the Wine file-bridge route checked only the live-execution flag,
trade permission and balance; typed CONFIRM REAL TRADE was UI-only there.
"""
from pathlib import Path

APP = (Path(__file__).parent / "app.py").read_text(encoding="utf-8")


def test_helper_requires_master_live_lease_bound_to_login_server():
    assert "def _require_file_live_authorization(p,m,claim,login,server):" in APP
    for needle in (
        "m['access_type']=='MASTER'",
        "m['account_mode']=='LIVE'",
        "claim.get('account_mode')=='LIVE'",
        "p['live_authorized_until']>time.time()",
        "str(p['live_authorized_login'])==str(login)",
        "str(p['live_authorized_server'])==str(server)",
        "'code':'LIVE_AUTHORIZATION_REQUIRED'",
    ):
        assert needle in APP, needle


def test_start_resume_file_route_enforces_live_authorization():
    assert "_require_file_live_authorization(p,m,_claim,_login,_server)" in APP
    # scan-only stays exempt (no execution allowed), non-scan LIVE is gated;
    # RESUME exemption is claim-verified, never the app's word alone
    assert "_scan_only=(x.config.get('scan_only') is True and" in APP
    assert "(x.action=='START' or _claim.get('scan_only') is True))" in APP
    assert "if m['account_mode']=='LIVE' and not _scan_only:" in APP


def test_opening_order_file_route_enforces_live_authorization():
    assert "if x.action in OPENING_ACTIONS: _require_file_live_authorization" in APP

import importlib.util
import os
import stat
from pathlib import Path

MODULE = Path(__file__).parent / "worker.py"
spec = importlib.util.spec_from_file_location("worker_c2", MODULE)
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)


def test_journal_failure_classes_are_bounded_and_secret_free(caplog):
    cases = {
        "2026.11.08 07:00:00.000 Network '00000000': authorization on Fixture-Demo failed (Invalid account)": "INVALID_ACCOUNT",
        "2026.11.08 07:01:00.000 Network '00000000': authorization on Fixture-Demo failed (Invalid password)": "WRONG_PASSWORD",
        "2026.11.08 07:02:00.000 Network '00000000': authorization on Fixture-Demo failed (No connection)": "NO_CONNECTION",
        "2026.11.08 07:03:00.000 Network '00000000': authorization on Fixture-Demo failed (Server not found)": "SERVER_NOT_FOUND",
        "2026.11.08 07:04:00.000 Network '00000000': authorization on Fixture-Demo failed (Account disabled)": "ACCOUNT_DISABLED",
        "2026.11.08 07:05:00.000 Network '00000000': authorization on Fixture-Demo failed (Connection timed out)": "TIMEOUT",
    }
    for text, expected in cases.items():
        code, message = worker.classify_mt5_journal_failure(text, broker="XM", server="XM-Demo")
        assert code == expected
        assert message
    unknown = "2026.11.08 07:06:00.000 Network '00000000': authorization on Fixture-Demo failed (MT5 error code: 451 - Synthetic Deriv response)"
    code, message = worker.classify_mt5_journal_failure(unknown, broker="Deriv", server="Deriv-Demo")
    assert code == "MT5_LOGIN_ERROR"
    assert message == "MT5 error code: 451 - Synthetic Deriv response"
    assert "broker=Deriv server=Deriv-Demo" in caplog.text
    assert "mt5_error_code=451" in caplog.text
    assert "raw_message=MT5 error code: 451 - Synthetic Deriv response" in caplog.text
    assert "00000000" not in caplog.text
    unrelated = "2026.11.08 07:07:00.000 Network status: network not allowed"
    code, message = worker.classify_mt5_journal_failure(unrelated)
    assert code == "MT5_LOGIN_ERROR"
    assert "network not allowed" in message.lower()


def test_investor_password_is_preferred_without_logging_or_persisting_it():
    account = {"login": "123", "server": "Demo", "password": "master-secret", "investor_password": "investor-secret"}
    assert worker.login_password(account) == "investor-secret"
    job = {"account": account}
    text = worker.ini_text(job, "INVESTOR", "EURUSD")
    assert "Password=investor-secret" in text
    assert "master-secret" not in text


def test_connect_config_is_private_and_never_contains_a_password(tmp_path):
    path = tmp_path / "startup.ini"
    worker.write_private(path, "[Common]\nLogin=123\nServer=Demo\n")
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert "password" not in path.read_text().lower()


def test_job_expiry_is_short_and_idempotent_in_bridge_source():
    bridge = (Path(__file__).parent.parent / "bridge" / "app.py").read_text()
    assert "CONNECT_JOB_TTL_SECONDS=600" in bridge
    assert "t+CONNECT_JOB_TTL_SECONDS" in bridge

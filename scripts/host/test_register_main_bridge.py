import importlib.util
import io
import urllib.request
from pathlib import Path
from unittest import mock

import pytest

SPEC = importlib.util.spec_from_file_location(
    "register_main_bridge", Path(__file__).with_name("register_main_bridge.py")
)
rmb = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(rmb)

AUTH_PAGE = (
    '<!doctype html><html lang="en"><head><meta charset="UTF-8"/>'
    '<meta name="authUrl" content="https://github.com/codespaces/auth/steady-lizard-abc123"/>'
)


class FakeResponse(io.BytesIO):
    def __init__(self, body: str, ctype: str, status: int = 200):
        super().__init__(body.encode())
        self.status = status
        self.headers = {"Content-Type": ctype}

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


def test_private_port_auth_page_fails_fast_with_explicit_reason():
    opener = mock.Mock(return_value=FakeResponse(AUTH_PAGE, "text/html"))
    with mock.patch.object(urllib.request, "urlopen", opener), mock.patch.object(rmb.time, "sleep") as sleep:
        with pytest.raises(RuntimeError, match="forwarded port is PRIVATE"):
            rmb.request_json("https://steady-lizard-abc123-8000.app.github.dev/health")
    assert opener.call_count == 1
    sleep.assert_not_called()


def test_render_html_cold_start_still_retries():
    responses = [FakeResponse("<html>waking</html>", "text/html"),
                 FakeResponse('{"status":"ok"}', "application/json")]
    with mock.patch.object(urllib.request, "urlopen", side_effect=responses), mock.patch.object(rmb.time, "sleep"):
        assert rmb.request_json("https://destinedfx-managed-bridge.onrender.com/bridge/discovery") == {"status": "ok"}


def test_auth_page_detector_ignores_json_and_plain_html():
    assert rmb.is_codespaces_auth_page(AUTH_PAGE)
    assert not rmb.is_codespaces_auth_page('{"authUrl":"x"}')
    assert not rmb.is_codespaces_auth_page("<html><body>Service waking</body></html>")

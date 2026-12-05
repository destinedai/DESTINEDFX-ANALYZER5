"""Real-network Biquote API check. No mocks, API key, or fixture data."""
import json
import time
import urllib.error
import urllib.parse
import urllib.request
import pytest


@pytest.mark.integration
def test_real_biquote_latest_batch_returns_positive_bid():
    query = urllib.parse.urlencode([("symbols", "XAUUSD"), ("symbols", "EURUSD")])
    request = urllib.request.Request(
        f"https://biquote.io/api/latest?{query}",
        headers={"Accept": "application/json"},
    )
    last_error = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                assert response.status == 200
                payload = json.loads(response.read().decode("utf-8"))
            rows = payload if isinstance(payload, list) else []
            if isinstance(payload, dict):
                for key in ("items", "data", "quotes", "ticks"):
                    if isinstance(payload.get(key), list):
                        rows = payload[key]
                        break
                if not rows and "bid" in payload:
                    rows = [payload]
                if not rows:
                    rows = [value for value in payload.values() if isinstance(value, dict) and "bid" in value]
            bids = [float(row.get("bid") or 0) for row in rows if isinstance(row, dict)]
            assert bids and any(value > 0 for value in bids), "Biquote latest batch returned no positive bid"
            return
        except urllib.error.HTTPError as exc:
            raise AssertionError(f"Biquote API returned HTTP {exc.code}") from exc
        except (urllib.error.URLError, TimeoutError) as exc:
            last_error = exc
            if attempt < 2:
                time.sleep(2 ** attempt)
    pytest.skip(f"Biquote integration endpoint is unreachable from this runner: {last_error}")

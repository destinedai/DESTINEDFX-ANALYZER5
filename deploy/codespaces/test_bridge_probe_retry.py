import re
import subprocess
from pathlib import Path

START = Path(__file__).with_name("start.sh").read_text(encoding="utf-8")
PROBE = re.search(r"^probe_bridge\(\) \{\n.*?^\}\n", START, re.M | re.S).group(0)


def run(tmp_path, codes):
    queue = tmp_path / "codes"
    queue.write_text("".join(f"{code}\n" for code in codes), encoding="utf-8")
    script = f"""
set -euo pipefail
sleep() {{ :; }}
http_code() {{ head -n1 '{queue}'; sed -i 1d '{queue}'; }}
{PROBE}
probe_bridge /v1/app/state
"""
    result = subprocess.run(["bash", "-c", script], capture_output=True, text=True, check=True)
    return result.stdout, len(queue.read_text().split())


def test_transient_tunnel_404_is_retried_until_the_bridge_answers(tmp_path):
    assert run(tmp_path, ["404", "404", "401", "999"]) == ("401", 1)


def test_unauthenticated_success_is_never_retried_away(tmp_path):
    assert run(tmp_path, ["200", "401"]) == ("200", 1)


def test_persistent_404_stays_a_failure_after_eight_attempts(tmp_path):
    assert run(tmp_path, ["404"] * 9) == ("404", 1)


def test_exact_status_codes_are_still_required():
    assert '"$live" != 200 || "$bad" != 401 || "$none" != 401' in START
    for line in ('live="$(probe_bridge /health/live)"', 'none="$(probe_bridge /v1/app/state)"'):
        assert line in START

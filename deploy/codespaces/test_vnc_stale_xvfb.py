import re
import subprocess
from pathlib import Path

SRC = Path(__file__).with_name("vnc-up.sh").read_text(encoding="utf-8")
BLOCK = re.search(r"  # A \"started\" record whose PID is dead.*?\n  fi\n", SRC, re.S).group(0)


def classify(prior_ownership, prior_pid, live_pid):
    script = f"""
prior_ownership={prior_ownership}; prior_pid={prior_pid}; XVFB_PID={live_pid}
{BLOCK}
echo "$prior_ownership"
"""
    out = subprocess.run(["bash", "-c", script], capture_output=True, text=True, check=True)
    return out.stdout.strip()


def test_dead_prior_pid_becomes_stale_and_is_adopted():
    assert classify("started", 999999, 4242) == "stale"


def test_live_prior_pid_that_differs_still_fails_closed():
    assert classify("started", 1, 4242) == "started"  # PID 1 is always alive


def test_same_pid_and_adopted_records_are_untouched():
    assert classify("started", 4242, 4242) == "started"
    assert classify("adopted", 999999, 4242) == "adopted"

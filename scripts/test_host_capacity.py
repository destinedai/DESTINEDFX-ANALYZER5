import importlib.util
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("host_capacity", ROOT / "scripts" / "linux-host" / "host_capacity.py")
hc = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(hc)
G = hc.GIB


def test_slots_follow_total_ram_exactly_without_rounding_up():
    assert hc.static_slots(5 * G - 1, 8) == 0
    assert hc.static_slots(5 * G, 8) == 1
    assert hc.static_slots(int(7.8 * G), 8) == 1
    assert hc.static_slots(8 * G, 8) == 2
    assert hc.static_slots(15 * G, 4) == 4
    assert hc.static_slots(64 * G, 2) == 2
    assert hc.static_slots(64 * G, 32) == hc.MAX_SLOTS


def test_refusal_names_the_rule_that_actually_failed():
    assert hc.refusal_reason(int(7.8 * G), 3 * G, 4, 2) == ""
    low_free = hc.refusal_reason(int(7.8 * G), 3 * G - 1, 2, 2)
    assert "available RAM" in low_free and "total RAM" not in low_free
    small = hc.refusal_reason(4 * G, int(3.5 * G), 2, 2)
    assert "total RAM 4.00 GiB is below 5 GiB (2 GiB OS reserve + 3 GiB per terminal)" in small
    assert "available RAM" not in small


def test_admit_cli_fails_closed_when_meminfo_is_unreadable(monkeypatch, capsys):
    monkeypatch.setattr(hc, "meminfo_bytes", lambda field: 0)
    assert hc.main(["admit", "--max", "2"]) == 1
    captured = capsys.readouterr()
    assert captured.out.strip() == "0" and "total RAM" in captured.err


def test_every_capacity_consumer_uses_the_shared_rules():
    for rel in ("deploy/codespaces/start.sh", "deploy/codespaces/first-run-check.sh",
                "scripts/linux-host/linux-slot-worker.py", "scripts/linux-host/install-self-hosted.sh"):
        assert "host_capacity" in (ROOT / rel).read_text(encoding="utf-8"), rel
    # The installer must copy the module that the installed worker imports.
    installer = (ROOT / "scripts/linux-host/install-self-hosted.sh").read_text(encoding="utf-8")
    assert "linux_isolation.py host_capacity.py host_lifecycle.py" in installer
    agent = (ROOT / "scripts/linux-host/host-agent.py").read_text(encoding="utf-8")
    assert hc.MIN_FREE_DISK_BYTES == 2 * G and "disk.free >= 2 * 1024**3" in agent

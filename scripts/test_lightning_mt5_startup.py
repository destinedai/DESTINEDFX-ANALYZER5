import os
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
HELPER = ROOT / "scripts/lightning/mt5_startup_config.sh"
BROKERS = ("DERIV", "EXNESS", "FBS", "ICMARKETS")


def write_config(tmp_path, broker, mode, scan_only):
    prefix = tmp_path / "prefix"
    terminal = tmp_path / "terminal"
    (terminal / "MQL5" / "Experts").mkdir(parents=True)
    (terminal / "MQL5" / "Experts" / "DestinedFXTraderEA.ex5").write_bytes(b"fake-ea")
    (terminal / "Config").mkdir()
    (terminal / "Config" / "common.ini").write_text("[Common]\r\nLogin=1\r\n", encoding="utf-8")
    env = dict(os.environ)
    env["MT5_CONFIG_PASSWORD"] = "fake-password"
    env["MT5_CONFIG_CERT_PASSWORD"] = "fake-cert"
    subprocess.run(
        [
            "bash",
            "-c",
            'source "$1"; shift; write_mt5_startup_config "$@"',
            "_",
            str(HELPER),
            str(terminal),
            str(prefix),
            broker,
            mode,
            "202946319",
            "Deriv-Demo",
            "pair-code-123",
            scan_only,
        ],
        check=True,
        env=env,
        capture_output=True,
        text=True,
    )
    return terminal, prefix


@pytest.mark.parametrize("broker", BROKERS)
@pytest.mark.parametrize("mode,scan_only", [("DEMO", "false"), ("LIVE", "true")])
def test_startup_config_is_valid_for_every_broker_and_mode(tmp_path, broker, mode, scan_only):
    terminal, prefix = write_config(tmp_path, broker, mode, scan_only)
    lower = broker.lower()
    config = prefix / "drive_c" / f"destinedfx-{lower}.ini"
    text = config.read_bytes().decode("utf-8")
    assert "\r\n" in text
    assert f"Login=202946319" in text
    assert "Server=Deriv-Demo" in text
    assert "[StartUp]" in text
    assert "Symbol=EURUSD" in text
    assert "Period=M15" in text
    assert "Expert=DestinedFXTraderEA" in text
    assert f"ExpertParameters=destinedfx-{lower}-{mode}.set" in text
    assert "AnalyzerMarketFeedEA" not in text
    assert "[Experts]" in text
    assert "AllowLiveTrading=1" in text
    assert "Enabled=1" in text
    assert "[WebRequest]" in text
    assert "http://127.0.0.1:8000" in text

    preset = terminal / "MQL5" / "Presets" / f"destinedfx-{lower}-{mode}.set"
    assert preset.is_file()
    assert (terminal / "MQL5" / "presets" / preset.name).is_file()
    assert (terminal / "MQL5" / "Profiles" / "Tester" / preset.name).is_file()
    preset_text = preset.read_bytes().decode("utf-8")
    # MT5 .set files are a raw Inp... list. [Common]/[Inputs] made the
    # terminal drop the preset, so the chart opened with no EA.
    assert "[Common]" not in preset_text
    assert "[Inputs]" not in preset_text
    assert preset_text.splitlines()[0].startswith(";")
    assert f"InpBroker={broker}" in preset_text
    assert "InpBridgeURL=http://127.0.0.1:8000" in preset_text
    assert "InpExpectedLogin=202946319" in preset_text
    assert "InpExpectedServer=Deriv-Demo" in preset_text
    assert f"InpExpectedAccountMode={mode}" in preset_text
    assert f"InpScanOnly={scan_only}" in preset_text
    assert "InpPairingCode=pair-code-123" in preset_text

    ea_config = terminal / "MQL5" / "Files" / "destinedfx_ea.ini"
    ea_text = ea_config.read_text(encoding="utf-8")
    assert "login=202946319" in ea_text
    assert "server=Deriv-Demo" in ea_text
    assert f"mode={mode}" in ea_text
    assert f"broker={broker}" in ea_text
    assert "bridge_url=http://127.0.0.1:8000" in ea_text
    assert "pairing_code=pair-code-123" in ea_text
    assert f"scan_only={scan_only}" in ea_text

    common = (terminal / "Config" / "common.ini").read_text(encoding="utf-8")
    assert common.count("[WebRequest]") == 1
    assert "AllowWebRequest=true" in common
    assert "http://127.0.0.1:8000" in common
    assert "http://localhost:8000" in common

    template = terminal / "MQL5" / "Profiles" / "Templates" / f"DestinedFX-{lower}-{mode}.tpl"
    assert template.is_file()
    template_text = template.read_bytes().decode("utf-8")
    assert "<expert>" in template_text
    assert "name=DestinedFXTraderEA" in template_text
    assert "path=Experts\\DestinedFXTraderEA.ex5" in template_text
    assert f"InpExpectedAccountMode={mode}" in template_text


def test_webrequest_urls_are_added_to_an_existing_section(tmp_path):
    terminal = tmp_path / "terminal"
    (terminal / "MQL5" / "Experts").mkdir(parents=True)
    (terminal / "MQL5" / "Experts" / "DestinedFXTraderEA.ex5").write_bytes(b"fake-ea")
    (terminal / "config").mkdir()
    (terminal / "config" / "common.ini").write_text(
        "[Common]\r\nLogin=1\r\n\r\n[WebRequest]\r\nAllowWebRequest=true\r\nURL=http://example.test\r\n",
        encoding="utf-8",
    )
    prefix = tmp_path / "prefix"
    env = dict(os.environ)
    env["MT5_CONFIG_PASSWORD"] = "fake-password"
    subprocess.run(
        [
            "bash",
            "-c",
            'source "$1"; shift; write_mt5_startup_config "$@"',
            "_",
            str(ROOT / "scripts/lightning/mt5_startup_config.sh"),
            str(terminal),
            str(prefix),
            "ICMARKETS",
            "LIVE",
            "202946319",
            "ICMarketsSC-Live",
            "pair-code-123",
            "true",
        ],
        check=True,
        env=env,
        capture_output=True,
        text=True,
    )
    common = (terminal / "config" / "common.ini").read_text(encoding="utf-8")
    assert "AllowWebRequest=true" in common
    assert "http://example.test" in common
    assert "http://127.0.0.1:8000" in common
    assert "http://localhost:8000" in common


def test_preset_is_a_raw_input_list(tmp_path):
    terminal, _ = write_config(tmp_path, "DERIV", "DEMO", "false")
    preset = terminal / "MQL5" / "Presets" / "destinedfx-deriv-DEMO.set"
    first = preset.read_bytes().decode("utf-8").splitlines()[0]
    assert first.startswith(";")
    assert "InpExpectedLogin" not in first
    assert "[Common]" not in preset.read_bytes().decode("utf-8")


def test_icmarkets_is_a_first_class_broker():
    out = subprocess.run(
        [
            "bash",
            "-c",
            'source "$1"; mt5_broker_dir_name ICMARKETS; '
            'mt5_broker_server_prefix ICMARKETS; mt5_broker_list',
            "_",
            str(ROOT / "scripts/lightning/mt5_brokers.sh"),
        ],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.splitlines()
    assert out[0] == "ICMarkets MT5"
    assert out[1] == "ICMarkets"
    assert "ICMARKETS" in out[2:]


def test_demo_and_live_secret_files_never_cross(tmp_path):
    secrets = tmp_path / ".data" / "secrets"
    secrets.mkdir(parents=True)
    (secrets / "exness-demo.ini").write_text(
        "Broker=EXNESS\nMode=DEMO\nLOGIN=111\nSERVER=Exness-Demo\nPASSWORD=x\n",
        encoding="utf-8",
    )
    (secrets / "exness-live.ini").write_text(
        "Broker=EXNESS\nMode=LIVE\nLOGIN=222\nSERVER=Exness-Live\nPASSWORD=y\n",
        encoding="utf-8",
    )
    (secrets / "mt5_login.ini").write_text(
        "LOGIN=202946319\nSERVER=Deriv-Demo\nPASSWORD=z\n",
        encoding="utf-8",
    )
    script = (
        'source "$1"; '
        'mt5_secret_file_for EXNESS LIVE "$2"; '
        'mt5_secret_file_for EXNESS DEMO "$2"; '
        'mt5_secret_file_for DERIV LIVE "$2" || echo NONE; '
        'mt5_secret_file_for DERIV DEMO "$2"'
    )
    out = subprocess.run(
        ["bash", "-c", script, "_", str(ROOT / "scripts/lightning/mt5_brokers.sh"), str(tmp_path)],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.splitlines()
    assert out[0].endswith("exness-live.ini")
    assert out[1].endswith("exness-demo.ini")
    assert out[2] == "NONE"
    assert out[3].endswith("mt5_login.ini")

def test_unknown_login_mode_is_not_guessed_as_demo(tmp_path):
    secrets = tmp_path / ".data" / "secrets"
    secrets.mkdir(parents=True)
    (secrets / "mt5_login.ini").write_text(
        "LOGIN=333\nSERVER=Deriv-Server\nPASSWORD=q\n",
        encoding="utf-8",
    )
    out = subprocess.run(
        [
            "bash",
            "-c",
            'source "$1"; mt5_secret_file_for DERIV DEMO "$2" || echo NONE',
            "_",
            str(ROOT / "scripts/lightning/mt5_brokers.sh"),
            str(tmp_path),
        ],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    assert out == "NONE"


ALLOWLIST = ROOT / "scripts/lightning/mt5_allowlist.py"


def _allowlist_fixture(tmp_path):
    terminal = tmp_path / "terminal"
    prefix = tmp_path / "prefix"
    (terminal / "Config").mkdir(parents=True)
    (terminal / "config").mkdir(parents=True)
    (terminal / "Config" / "common.ini").write_bytes(
        b"\r\n[WebRequest]\r\nAllowWebRequest=1\r\n"
    )
    (terminal / "config" / "common.ini").write_bytes(
        b"\xff\xfe" + "[Common]\r\nEnvironment=ABC\r\n\r\n[WebRequest]\r\nAllowWebRequest=1\r\nURL=http://example.test\r\n".encode("utf-16-le")
    )
    (terminal / "config" / "terminal.ini").write_bytes(
        b"\xff\xfe" + "[Common]\r\nLogin=1\r\n\r\n[Experts]\r\nAllowLiveTrading=0\r\n".encode("utf-16-le")
    )
    (terminal / "Config" / "terminal.ini").write_bytes(
        b"\xff\xfe" + "[Common]\r\nLogin=1\r\n\r\n[Experts]\r\nAllowLiveTrading=0\r\n".encode("utf-16-le")
    )
    return terminal, prefix


def _read_ini(path):
    raw = path.read_bytes()
    if raw.startswith(b"\xff\xfe"):
        return raw[2:].decode("utf-16-le"), True
    return raw.decode("utf-8"), False


def _run_allowlist(terminal, prefix, broker, mode="DEMO"):
    return subprocess.run(
        [
            sys.executable,
            str(ALLOWLIST),
            "--broker", broker,
            "--terminal-dir", str(terminal),
            "--prefix", str(prefix),
            "--mode", mode,
        ],
        check=True,
        capture_output=True,
        text=True,
    )


@pytest.mark.parametrize("broker", BROKERS)
@pytest.mark.parametrize("mode", ["DEMO", "LIVE"])
def test_webrequest_allowlist_for_every_broker_and_mode(tmp_path, broker, mode):
    terminal, prefix = _allowlist_fixture(tmp_path)
    first = _run_allowlist(terminal, prefix, broker, mode)
    assert f"WEBREQUEST ALLOWLIST: broker={broker} " in first.stdout
    assert "file=" in first.stdout
    assert "urls=http://127.0.0.1:8000,http://localhost:8000" in first.stdout

    expected = [
        terminal / "Config" / "common.ini",
        terminal / "config" / "common.ini",
        terminal / "Config" / "experts.ini",
        terminal / "config" / "experts.ini",
        terminal / "config" / "terminal.ini",
        terminal / "Config" / "terminal.ini",
    ]
    before = {path: path.read_bytes() for path in expected}
    for path in expected:
        text, is_utf16 = _read_ini(path)
        assert is_utf16, path
        assert "AllowWebRequest=true" in text, path
        assert text.count("URL=http://127.0.0.1:8000") == 1, path
        assert text.count("URL0=http://127.0.0.1:8000") == 1, path
        assert text.count("URL1=http://localhost:8000") == 1, path
        if path.name == "common.ini":
            assert "http://example.test" in text, path
        if path.name in {"experts.ini", "terminal.ini"}:
            assert "AllowLiveTrading=1" in text, path
            assert "AllowDllImport=1" in text, path
            assert "Enabled=1" in text, path
    assert "[Common]" in _read_ini(terminal / "Config" / "common.ini")[0]

    second = _run_allowlist(terminal, prefix, broker, mode)
    assert f"WEBREQUEST ALLOWLIST: broker={broker} " in second.stdout
    for path in expected:
        assert path.read_bytes() == before[path], f"{path} changed on second run"


def test_allowlist_does_not_write_deriv_program_for_other_brokers(tmp_path):
    terminal, prefix = _allowlist_fixture(tmp_path)
    program = prefix / "drive_c" / "Program" / "config"
    program.mkdir(parents=True)
    untouched = program / "common.ini"
    untouched.write_bytes(b"[Common]\r\nLogin=9\r\n")
    _run_allowlist(terminal, prefix, "FBS", "DEMO")
    assert untouched.read_bytes() == b"[Common]\r\nLogin=9\r\n"

    _run_allowlist(terminal, prefix, "DERIV", "DEMO")
    assert "AllowWebRequest=true" in _read_ini(untouched)[0]


def test_allowlist_creates_missing_config_folder(tmp_path):
    terminal = tmp_path / "terminal"
    (terminal / "Config").mkdir(parents=True)
    (terminal / "Config" / "common.ini").write_bytes(
        b"\xff\xfe" + "[Common]\r\nLogin=1\r\n".encode("utf-16-le")
    )
    prefix = tmp_path / "prefix"
    _run_allowlist(terminal, prefix, "EXNESS", "DEMO")
    assert (terminal / "config" / "common.ini").is_file()
    assert "AllowWebRequest=true" in _read_ini(terminal / "config" / "common.ini")[0]
    assert "AllowWebRequest=true" in _read_ini(terminal / "Config" / "experts.ini")[0]

import os
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
HELPER = ROOT / "scripts/lightning/mt5_startup_config.sh"
BROKERS = ("DERIV", "EXNESS", "FBS", "HFM", "XS")


def write_config(tmp_path, broker, mode, scan_only):
    prefix = tmp_path / "prefix"
    terminal = tmp_path / "terminal"
    (terminal / "MQL5" / "Experts").mkdir(parents=True)
    (terminal / "MQL5" / "Experts" / "DestinedFXTraderEA.ex5").write_bytes(b"fake-ea")
    (terminal / "config").mkdir()
    (terminal / "config" / "common.ini").write_text("[Common]\r\nLogin=1\r\n", encoding="utf-8")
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
    assert "[Common]" in preset_text
    assert "[Inputs]" in preset_text
    assert "Expert=DestinedFXTraderEA" in preset_text
    assert "Symbol=EURUSD" in preset_text
    assert "Period=M15" in preset_text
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

    common = (terminal / "config" / "common.ini").read_text(encoding="utf-8")
    assert common.count("[WebRequest]") == 1
    assert "http://127.0.0.1:8000" in common


def test_preset_is_an_ini_not_a_raw_input_list(tmp_path):
    terminal, _ = write_config(tmp_path, "DERIV", "DEMO", "false")
    preset = terminal / "MQL5" / "Presets" / "destinedfx-deriv-DEMO.set"
    first = preset.read_bytes().decode("utf-8").splitlines()[0]
    assert first.startswith(";")
    assert "[Common]" in preset.read_bytes().decode("utf-8")
    assert "InpExpectedLogin" not in first

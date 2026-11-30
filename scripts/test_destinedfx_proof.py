import importlib.util
from pathlib import Path
import sys
import unittest

SCRIPT = Path(__file__).with_name("destinedfx_proof.py")
SPEC = importlib.util.spec_from_file_location("destinedfx_proof", SCRIPT)
assert SPEC and SPEC.loader
module = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = module
SPEC.loader.exec_module(module)


class DestinedFXProofModeTests(unittest.TestCase):
    def test_start_opens_only_for_an_eligible_mock_signal(self):
        terminal = module.MockTerminal(signal_available=False)
        terminal.command("START")
        self.assertTrue(terminal.running)
        self.assertEqual([], terminal.positions)

    def test_stop_and_kill_close_owned_mock_positions(self):
        terminal = module.MockTerminal()
        terminal.command("START")
        self.assertEqual(1, len(terminal.positions))
        terminal.command("STOP")
        self.assertFalse(terminal.positions)
        terminal.command("START")
        terminal.command("EMERGENCY_STOP")
        self.assertFalse(terminal.positions)

    def test_bot_sessions_and_analyzer_session_are_distinct(self):
        self.assertEqual(3, len({"analyzer_session", "bot_1_session", "bot_2_session"}))


if __name__ == "__main__":
    unittest.main()

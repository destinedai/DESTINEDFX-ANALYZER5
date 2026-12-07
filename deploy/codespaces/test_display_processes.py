from __future__ import annotations

import importlib.util
from pathlib import Path

MODULE = Path(__file__).with_name("display_processes.py")
SPEC = importlib.util.spec_from_file_location("display_processes", MODULE)
display = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(display)


def test_xvfb_adoption_requires_exact_owner_executable_and_arguments():
    args = ["Xvfb", ":99", "-screen", "0", "1280x800x24", "-nolisten", "tcp"]
    assert display.matches_xvfb("/usr/bin/Xvfb", args, 1000, 1000)
    assert not display.matches_xvfb("/usr/bin/Xvfb", args, 1001, 1000)
    assert not display.matches_xvfb("/tmp/Xvfb", args, 1000, 1000)
    assert not display.matches_xvfb("/usr/bin/Xvfb", args[:-1] + ["tcp6"], 1000, 1000)
    assert not display.matches_xvfb("/usr/bin/Xvfb", ["Xvfb", ":98", *args[2:]], 1000, 1000)


def test_only_unauthenticated_legacy_x11vnc_is_selected_for_replacement():
    legacy = [
        "x11vnc", "-display", ":99", "-localhost", "-forever",
        "-shared", "-nopw", "-rfbport", "5900", "-noxdamage",
    ]
    assert display.matches_legacy_x11vnc("/usr/bin/x11vnc", legacy, 1000, 1000)
    secured = legacy.copy()
    secured.remove("-nopw")
    secured.extend(["-passwdfile", "/private/vnc.pass"])
    assert not display.matches_legacy_x11vnc("/usr/bin/x11vnc", secured, 1000, 1000)
    assert not display.matches_legacy_x11vnc("/usr/bin/x11vnc", legacy, 0, 1000)
    assert not display.matches_legacy_x11vnc("/usr/bin/x11vnc", legacy, 1000, 1001)


def test_only_exact_authenticated_loopback_x11vnc_is_selected_for_recovery(tmp_path):
    password_file = tmp_path / "vnc.pass"
    args = [
        "x11vnc", "-display", ":99", "-localhost", "-forever", "-shared",
        "-repeat", "-noxdamage", "-noxfixes", "-noxrecord", "-wait", "5",
        "-defer", "5", "-passwdfile", str(password_file), "-rfbport", "5900",
    ]
    assert display.matches_managed_x11vnc("/usr/bin/x11vnc", args, 1000, 1000, str(password_file))
    assert not display.matches_managed_x11vnc("/usr/bin/x11vnc", args, 0, 1000, str(password_file))
    assert not display.matches_managed_x11vnc("/tmp/x11vnc", args, 1000, 1000, str(password_file))
    assert not display.matches_managed_x11vnc(
        "/usr/bin/x11vnc", args[:-2] + ["5901"], 1000, 1000, str(password_file)
    )
    assert not display.matches_managed_x11vnc(
        "/usr/bin/x11vnc", args[:-4] + ["/other/vnc.pass", "-rfbport", "5900"],
        1000, 1000, str(password_file)
    )
    wildcard = args.copy()
    wildcard.remove("-localhost")
    assert not display.matches_managed_x11vnc(
        "/usr/bin/x11vnc", wildcard, 1000, 1000, str(password_file)
    )


def test_orphaned_authenticated_x11vnc_cleanup_requires_private_password_file(tmp_path):
    from unittest.mock import patch
    import os

    password_file = tmp_path / "vnc.pass"
    password_file.write_text("fixture-secret\n", encoding="utf-8")
    password_file.chmod(0o600)
    uid = os.getuid()
    args = [
        "x11vnc", "-display", ":99", "-localhost", "-forever", "-shared",
        "-repeat", "-noxdamage", "-noxfixes", "-noxrecord", "-wait", "5",
        "-defer", "5", "-passwdfile", str(password_file), "-rfbport", "5900",
    ]
    item = {
        "pid": 4321, "uid": uid, "args": args, "exe": "/usr/bin/x11vnc",
        "state": "S", "start_ticks": 501,
    }
    proc_root = tmp_path / "proc"
    (proc_root / "4321").mkdir(parents=True)
    with patch.object(display, "_snapshot", return_value=item), \
         patch.object(display, "_terminate_verified", return_value=True) as terminate:
        assert display.cleanup_orphan_managed_x11vnc(password_file, proc_root, uid) == ["x11vnc:4321"]
    terminate.assert_called_once_with(item, uid)

    password_file.chmod(0o644)
    with patch.object(display, "_snapshot", return_value=item):
        try:
            display.cleanup_orphan_managed_x11vnc(password_file, proc_root, uid)
        except RuntimeError as exc:
            assert "owner-only" in str(exc)
        else:
            raise AssertionError("insecure password file must block orphan cleanup")


def test_vnc_selfcheck_uses_positional_loopback_bind_contract():
    source = Path(__file__).with_name("vnc-selfcheck.py").read_text(encoding="utf-8")
    assert "DISPLAY_MODULE.matches_managed_websockify" in source
    assert 'args.index("--listen")' not in source
    assert "127.0.0.1:6080" in Path(__file__).with_name("display_processes.py").read_text(encoding="utf-8")


def test_only_exact_loopback_managed_websockify_is_selected_for_recovery():
    args = [
        "/usr/bin/python3", "/usr/bin/websockify", "--web=/usr/share/novnc",
        "--heartbeat=30", "--idle-timeout=0", "127.0.0.1:6080", "127.0.0.1:5900",
    ]
    assert display.matches_managed_websockify("/usr/bin/python3.12", args, 1000, 1000)
    assert not display.matches_managed_websockify("/usr/bin/python3.12", args, 0, 1000)
    wildcard = args.copy()
    wildcard[-2] = "6080"
    assert not display.matches_managed_websockify("/usr/bin/python3.12", wildcard, 1000, 1000)
    exposed = args.copy()
    exposed.insert(2, "--listen=0.0.0.0")
    assert not display.matches_managed_websockify("/usr/bin/python3.12", exposed, 1000, 1000)
    wrong_target = args.copy()
    wrong_target[-1] = "127.0.0.1:5901"
    assert not display.matches_managed_websockify("/usr/bin/python3.12", wrong_target, 1000, 1000)


def test_orphaned_managed_websockify_cleanup_uses_verified_pidfd(tmp_path):
    from unittest.mock import patch
    import os

    args = [
        "/usr/bin/python3", "/usr/bin/websockify", "--web=/usr/share/novnc",
        "--heartbeat=30", "--idle-timeout=0", "127.0.0.1:6080", "127.0.0.1:5900",
    ]
    item = {
        "pid": 4322, "uid": os.getuid(), "args": args,
        "exe": "/usr/bin/python3.12", "state": "S", "start_ticks": 502,
    }
    proc_root = tmp_path / "proc"
    (proc_root / "4322").mkdir(parents=True)
    with patch.object(display, "_snapshot", return_value=item), \
         patch.object(display, "_terminate_verified", return_value=True) as terminate:
        assert display.cleanup_orphan_managed_websockify(proc_root, os.getuid()) == ["websockify:4322"]
    terminate.assert_called_once_with(item, os.getuid())


def test_only_wildcard_legacy_websockify_is_selected_for_replacement():
    legacy = [
        "/usr/bin/python3", "/usr/bin/websockify", "--web=/usr/share/novnc",
        "--heartbeat=30", "--idle-timeout=0", "6080", "127.0.0.1:5900",
    ]
    assert display.matches_legacy_websockify("/usr/bin/python3", legacy, 1000, 1000)
    loopback = legacy.copy()
    loopback[2:2] = ["--listen", "127.0.0.1"]
    assert not display.matches_legacy_websockify("/usr/bin/python3", loopback, 1000, 1000)
    assert not display.matches_legacy_websockify("/usr/bin/python3", legacy, 0, 1000)
    assert not display.matches_legacy_websockify("/usr/bin/python3", legacy[:-1], 1000, 1000)

def test_websockify_must_be_python_runner_for_known_system_service():
    legacy = [
        "/usr/bin/python3", "/usr/bin/websockify", "--web=/usr/share/novnc",
        "--heartbeat=30", "--idle-timeout=0", "6080", "127.0.0.1:5900",
    ]
    assert not display.matches_legacy_websockify("/bin/bash", legacy, 1000, 1000)


if __name__ == "__main__":
    test_xvfb_adoption_requires_exact_owner_executable_and_arguments()
    test_only_unauthenticated_legacy_x11vnc_is_selected_for_replacement()
    test_only_exact_authenticated_loopback_x11vnc_is_selected_for_recovery(Path("/tmp"))
    test_only_exact_loopback_managed_websockify_is_selected_for_recovery()
    test_only_wildcard_legacy_websockify_is_selected_for_replacement()
    test_websockify_must_be_python_runner_for_known_system_service()
    print("PASS: display process identity regressions")



def _verified_x11vnc_snapshot(**changes):
    row = {
        "pid": 4321,
        "uid": 1000,
        "args": ["x11vnc", "-display", ":99", "-localhost", "-rfbport", "5900", "-passwdfile", "/state/vnc.pass"],
        "exe": "/usr/bin/x11vnc",
        "state": "S",
        "start_ticks": 501,
    }
    row.update(changes)
    return row


def test_legacy_cleanup_pidfd_rechecks_full_identity_before_signalling():
    from unittest.mock import patch
    import signal

    expected = _verified_x11vnc_snapshot()
    with patch.object(display, "_snapshot", side_effect=[
        expected,
        _verified_x11vnc_snapshot(start_ticks=502),
    ]), patch.object(display.os, "pidfd_open", return_value=77), \
         patch.object(display.os, "close") as close_fd, \
         patch.object(display.signal, "pidfd_send_signal") as send_signal:
        assert display._terminate_verified(expected, 1000) is False
    close_fd.assert_called_once_with(77)
    send_signal.assert_not_called()


def test_legacy_cleanup_signals_only_pinned_process_with_sigterm():
    from unittest.mock import patch
    import signal

    expected = _verified_x11vnc_snapshot()
    snapshots = [expected, expected, None]
    with patch.object(display, "_snapshot", side_effect=lambda *_args: snapshots.pop(0)), \
         patch.object(display.os, "pidfd_open", return_value=78), \
         patch.object(display.os, "close"), \
         patch.object(display.signal, "pidfd_send_signal") as send_signal:
        assert display._terminate_verified(expected, 1000) is True
    send_signal.assert_called_once_with(78, signal.SIGTERM)

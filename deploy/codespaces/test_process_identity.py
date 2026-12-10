from __future__ import annotations

import importlib.util
import json
import os
import signal
from pathlib import Path
from unittest.mock import patch

MODULE = Path(__file__).with_name("process_identity.py")
SPEC = importlib.util.spec_from_file_location("process_identity", MODULE)
identity = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(identity)


def process(**changes):
    row = {
        "pid": 4242,
        "start_ticks": 100,
        "uid": os.geteuid(),
        "exe": os.path.realpath("/usr/bin/python3"),
        "args": ["/usr/bin/python3", "/workspace/worker.py", "--loop", "--interval", "3"],
        "state": "S",
    }
    row.update(changes)
    return row


def record(tmp_path: Path):
    path = tmp_path / "runtime" / "worker.identity.json"
    identity.write_record(path, process())
    return path


def test_root_service_discovery_requires_unique_exact_uid_exe_and_argv():
    from unittest.mock import patch

    good = process(uid=0, exe=os.path.realpath("/usr/bin/python3"),
                   args=["python3", "/repo/scripts/linux-host/host-agent.py", "--host", "127.0.0.1", "--port", "8787"])
    wrong = process(uid=0, exe=os.path.realpath("/usr/bin/python3"),
                    args=["python3", "/repo/other.py", "--host", "127.0.0.1", "--port", "8787"])
    entries = [Path("/proc/101"), Path("/proc/102")]
    with patch.object(Path, "iterdir", return_value=entries), \
         patch.object(identity, "snapshot", side_effect=[good, wrong]):
        found = identity.find_and_capture_identity(
            expected_uid=0,
            expected_exe=os.path.realpath("/usr/bin/python3"),
            expected_args=["/repo/scripts/linux-host/host-agent.py", "--host", "127.0.0.1", "--port", "8787"],
        )
    assert found["pid"] == 4242
    assert found["uid"] == 0
    assert found["args"] == good["args"]


def test_root_service_discovery_rejects_ambiguous_matches():
    from unittest.mock import patch

    good = process(uid=0, exe=os.path.realpath("/usr/bin/python3"),
                   args=["python3", "/repo/scripts/linux-host/host-agent.py", "--host", "127.0.0.1", "--port", "8787"])
    with patch.object(Path, "iterdir", return_value=[Path("/proc/101"), Path("/proc/102")]), \
         patch.object(identity, "snapshot", side_effect=[good, {**good, "pid": 4243}]):
        try:
            identity.find_and_capture_identity(
                expected_uid=0,
                expected_exe=os.path.realpath("/usr/bin/python3"),
                expected_args=["/repo/scripts/linux-host/host-agent.py", "--host", "127.0.0.1", "--port", "8787"],
            )
        except identity.IdentityError as exc:
            assert "exactly one" in str(exc)
        else:
            raise AssertionError("ambiguous root services must not be adopted")


def test_capture_records_complete_linux_process_identity(tmp_path):
    path = tmp_path / "runtime" / "worker.identity.json"
    with patch.object(identity, "snapshot", return_value=process()):
        captured = identity.capture_identity(
            4242, expected_uid=os.geteuid(),
            expected_fragment="worker.py --loop",
            expected_exe="/usr/bin/python3",
            timeout_seconds=0,
        )
    identity.write_record(path, captured)
    result = identity.read_record(path)
    assert result == {key: process()[key] for key in identity.IDENTITY_FIELDS}
    assert path.stat().st_mode & 0o777 == 0o600
    assert path.parent.stat().st_mode & 0o777 == 0o700


def test_capture_rejects_wrong_uid_executable_or_expected_argv():
    with patch.object(identity, "snapshot", return_value=process(uid=2000)):
        try:
            identity.capture_identity(4242, expected_uid=os.geteuid(), timeout_seconds=0)
        except identity.IdentityError:
            pass
        else:
            raise AssertionError("wrong UID must be rejected")
    with patch.object(identity, "snapshot", return_value=process(exe="/tmp/python3")):
        try:
            identity.capture_identity(4242, expected_uid=os.geteuid(), expected_exe="/usr/bin/python3", timeout_seconds=0)
        except identity.IdentityError:
            pass
        else:
            raise AssertionError("wrong executable must be rejected")
    with patch.object(identity, "snapshot", return_value=process(args=["/usr/bin/python3", "other.py"])):
        try:
            identity.capture_identity(4242, expected_uid=os.geteuid(), expected_fragment="worker.py", timeout_seconds=0)
        except identity.IdentityError:
            pass
        else:
            raise AssertionError("wrong command line must be rejected")


def test_pid_reuse_with_new_start_ticks_is_never_signalled(tmp_path):
    path = record(tmp_path)
    sent = []
    with patch.object(identity, "snapshot", return_value=process(start_ticks=101)):
        try:
            identity.stop_record(path, kill_process=lambda pid, sig: sent.append((pid, sig)))
        except identity.IdentityError as exc:
            assert "left untouched" in str(exc)
        else:
            raise AssertionError("PID reuse must fail closed")
    assert sent == []
    assert path.exists()


def test_uid_executable_and_exact_argv_changes_are_never_signalled(tmp_path):
    mutations = [
        {"uid": 2000},
        {"exe": "/tmp/other"},
        {"args": ["/usr/bin/python3", "unrelated.py", "--loop"]},
    ]
    for mutation in mutations:
        path = record(tmp_path)
        sent = []
        with patch.object(identity, "snapshot", return_value=process(**mutation)):
            try:
                identity.stop_record(path, kill_process=lambda pid, sig: sent.append((pid, sig)))
            except identity.IdentityError:
                pass
            else:
                raise AssertionError(f"identity mutation was accepted: {mutation}")
        assert sent == []


def test_verified_process_receives_only_sigterm_and_record_clears_after_exit(tmp_path):
    path = record(tmp_path)
    states = [process(), None]
    sent = []

    def take_snapshot(_pid, _root=Path("/proc")):
        return states.pop(0)

    with patch.object(identity, "snapshot", side_effect=take_snapshot):
        stopped = identity.stop_record(
            path,
            kill_process=lambda pid, sig: sent.append((pid, sig)),
            timeout_seconds=1,
            sleep=lambda _seconds: None,
            clock=lambda: 0,
        )
    assert stopped is True
    assert sent == [(4242, signal.SIGTERM)]
    assert not path.exists()


def test_pidfd_revalidation_closes_pid_reuse_window_before_signal(tmp_path):
    path = record(tmp_path)
    fake_pidfd = os.open(os.devnull, os.O_RDONLY)
    with patch.object(identity.os, "pidfd_open", return_value=fake_pidfd) as open_pidfd, \
         patch.object(identity.os, "close", wraps=os.close) as close_fd, \
         patch.object(identity.signal, "pidfd_send_signal") as send_signal, \
         patch.object(identity, "snapshot", side_effect=[process(), process(start_ticks=101)]):
        try:
            identity.stop_record(path)
        except identity.IdentityError as exc:
            assert "after pidfd open" in str(exc)
        else:
            raise AssertionError("a PID reused between lookup and pidfd revalidation must fail closed")
    open_pidfd.assert_called_once_with(4242, 0)
    close_fd.assert_any_call(fake_pidfd)
    send_signal.assert_not_called()


def test_pidfd_success_signals_only_the_pinned_verified_process(tmp_path):
    path = record(tmp_path)
    fake_pidfd = os.open(os.devnull, os.O_RDONLY)
    with patch.object(identity.os, "pidfd_open", return_value=fake_pidfd) as open_pidfd, \
         patch.object(identity.os, "close", wraps=os.close) as close_fd, \
         patch.object(identity.signal, "pidfd_send_signal") as send_signal, \
         patch.object(identity, "snapshot", side_effect=[process(), process(), None]):
        stopped = identity.stop_record(
            path, timeout_seconds=1, sleep=lambda _seconds: None, clock=lambda: 0
        )
    assert stopped is True
    open_pidfd.assert_called_once_with(4242, 0)
    close_fd.assert_any_call(fake_pidfd)
    send_signal.assert_called_once_with(fake_pidfd, signal.SIGTERM)
    assert not path.exists()


def test_unresponsive_verified_process_is_not_killed_or_escalated(tmp_path):
    path = record(tmp_path)
    sent = []
    with patch.object(identity, "snapshot", return_value=process()):
        try:
            identity.stop_record(
                path,
                kill_process=lambda pid, sig: sent.append((pid, sig)),
                timeout_seconds=0,
                sleep=lambda _seconds: None,
                clock=lambda: 0,
            )
        except identity.IdentityError as exc:
            assert "refusing SIGKILL" in str(exc)
        else:
            raise AssertionError("unresponsive process should be reported")
    assert sent == [(4242, signal.SIGTERM)]
    assert path.exists()


def test_malformed_and_world_accessible_identity_records_fail_closed(tmp_path):
    path = record(tmp_path)
    path.chmod(0o644)
    try:
        identity.read_record(path)
    except identity.IdentityError:
        pass
    else:
        raise AssertionError("world-readable identity record must be rejected")
    path.write_text(json.dumps({"version": 999}), encoding="utf-8")
    path.chmod(0o600)
    try:
        identity.read_record(path)
    except identity.IdentityError:
        pass
    else:
        raise AssertionError("unknown identity record version must be rejected")



def test_user_owned_record_cannot_claim_root_process_identity(tmp_path):
    if os.geteuid() == 0:
        return
    path = tmp_path / "runtime" / "root-agent.identity.json"
    identity.write_record(path, process(uid=0))
    try:
        identity.read_record(path)
    except identity.IdentityError as exc:
        assert "file owner" in str(exc)
    else:
        raise AssertionError("a user-owned file must not impersonate a root process record")


def test_symlink_process_identity_record_is_rejected(tmp_path):
    target = record(tmp_path)
    link = target.parent / "linked.identity.json"
    link.symlink_to(target)
    try:
        identity.read_record(link)
    except identity.IdentityError:
        pass
    else:
        raise AssertionError("process identity records must not follow symlinks")



def test_privileged_writer_refuses_public_runtime_directory_without_chmod(tmp_path):
    public_dir = tmp_path / "public-runtime"
    public_dir.mkdir()
    public_dir.chmod(0o755)
    record_path = public_dir / "root-agent.identity.json"
    with patch.object(identity.os, "geteuid", return_value=0):
        try:
            identity.write_record(record_path, process(uid=0))
        except identity.IdentityError as exc:
            assert "non-private" in str(exc)
        else:
            raise AssertionError("root must refuse a public runtime directory")
    assert public_dir.stat().st_mode & 0o777 == 0o755
    assert not record_path.exists()


def test_privileged_writer_refuses_symlinked_runtime_directory(tmp_path):
    target = tmp_path / "private-target"
    target.mkdir()
    target.chmod(0o700)
    link = tmp_path / "runtime-link"
    link.symlink_to(target, target_is_directory=True)
    with patch.object(identity.os, "geteuid", return_value=0):
        try:
            identity.write_record(link / "root-agent.identity.json", process(uid=0))
        except identity.IdentityError:
            pass
        else:
            raise AssertionError("root must refuse a symlinked runtime directory")
    assert target.stat().st_mode & 0o777 == 0o700
    assert not (target / "root-agent.identity.json").exists()


def test_verify_record_pid_checks_protected_record_without_trusting_ledger_only(tmp_path):
    path = record(tmp_path)
    assert identity.verify_record_pid(path, 4242) is True
    try:
        identity.verify_record_pid(path, 4243)
    except identity.IdentityError as exc:
        assert "ledger PID does not match" in str(exc)
    else:
        raise AssertionError("PID ledger mismatch must fail closed")


def test_verify_record_pid_rejects_invalid_expected_pid(tmp_path):
    path = record(tmp_path)
    for bad_pid in (0, 1, -1):
        try:
            identity.verify_record_pid(path, bad_pid)
        except identity.IdentityError as exc:
            assert "expected ledger PID is invalid" in str(exc)
        else:
            raise AssertionError("invalid PID ledger entry must fail closed")


def test_retire_only_removes_record_after_exact_process_is_gone(tmp_path):
    path = record(tmp_path)
    with patch.object(identity, "snapshot", return_value=None):
        assert identity.retire_record_if_gone(path) is True
    assert not path.exists()


def test_retire_keeps_live_or_pid_reused_process_record(tmp_path):
    path = record(tmp_path)
    with patch.object(identity, "snapshot", return_value=process()):
        try:
            identity.retire_record_if_gone(path)
        except identity.IdentityError as exc:
            assert "still running" in str(exc)
        else:
            raise AssertionError("live process identity record must not be retired")
    assert path.exists()
    with patch.object(identity, "snapshot", return_value=process(start_ticks=101)):
        try:
            identity.retire_record_if_gone(path)
        except identity.IdentityError as exc:
            assert "PID no longer matches" in str(exc)
        else:
            raise AssertionError("PID-reused record must not be retired")
    assert path.exists()


def test_find_capture_cli_accepts_service_argv_flags_after_expected_args(tmp_path):
    """Exercise the exact CLI shape used to attest the root host-agent."""
    import subprocess
    import sys
    import time

    target = tmp_path / "host-agent-fixture.py"
    target.write_text("import time\ntime.sleep(60)\n", encoding="utf-8")
    runtime = tmp_path / "runtime"
    runtime.mkdir(mode=0o700)
    runtime.chmod(0o700)
    record_path = runtime / "host-agent.identity.json"
    target_args = [
        str(target),
        "--host", "127.0.0.1",
        "--port", "8787",
    ]

    child = subprocess.Popen(
        [sys.executable, *target_args],
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    try:
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline:
            current = identity.snapshot(child.pid)
            if current is not None and current["state"] not in {"Z", "X"}:
                break
            if child.poll() is not None:
                raise AssertionError("host-agent fixture exited before identity discovery")
            time.sleep(0.02)
        else:
            raise AssertionError("host-agent fixture did not become visible in /proc")

        command = [
            sys.executable,
            str(MODULE),
            "find-capture",
            "--record", str(record_path),
            "--expected-uid", str(os.getuid()),
            "--expected-exe", sys.executable,
            "--expected-args",
            *target_args,
        ]
        result = subprocess.run(
            command,
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        assert result.returncode == 0, result.stdout + result.stderr
        captured = identity.read_record(record_path)
        assert captured["pid"] == child.pid
        assert captured["uid"] == os.getuid()
        assert captured["args"][1:] == target_args
    finally:
        if child.poll() is None:
            child.send_signal(signal.SIGTERM)
        child.wait(timeout=5)


def exiting(**changes):
    return process(state="R", args=[], exe="/proc/4242/exe", **changes)


def test_exiting_process_is_waited_for_not_reported_as_changed(tmp_path):
    path = record(tmp_path)
    signals = []
    with patch.object(identity, "snapshot", side_effect=[process(), exiting(), exiting(), None]):
        assert identity.stop_record(path, kill_process=lambda *a: signals.append(a), sleep=lambda _: None)
    assert signals == [(4242, signal.SIGTERM)]
    assert not path.exists()


def test_process_already_exiting_is_not_signalled(tmp_path):
    path = record(tmp_path)
    signals = []
    with patch.object(identity, "snapshot", side_effect=[exiting(), None]):
        assert identity.stop_record(path, kill_process=lambda *a: signals.append(a), sleep=lambda _: None)
    assert signals == []


def test_reused_pid_with_empty_argv_is_still_refused(tmp_path):
    path = record(tmp_path)
    signals = []
    with patch.object(identity, "snapshot", return_value=exiting(start_ticks=101)):
        try:
            identity.stop_record(path, kill_process=lambda *a: signals.append(a), sleep=lambda _: None)
        except identity.IdentityError as exc:
            assert "left untouched" in str(exc)
        else:
            raise AssertionError("a different kernel process must never be treated as exiting")
    assert signals == [] and path.exists()

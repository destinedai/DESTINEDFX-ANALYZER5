import json, os, stat, threading
from pathlib import Path
import pytest
import host_identity as hi


def mountinfo(tmp_path, data_dir, fstype):
    f = tmp_path / "mountinfo"
    f.write_text(f"36 25 8:1 / {data_dir} rw - {fstype} /dev/sda1 rw\n25 1 0:1 / / rw - ext4 /dev/sda rw\n")
    return str(f)


@pytest.fixture(autouse=True)
def test_user_is_the_trusted_owner(monkeypatch):
    """Test-only injection: CI is not root. Every ownership and mode check still runs."""
    monkeypatch.setattr(hi, "TRUSTED_OWNER_UID", os.getuid())


@pytest.fixture
def env(tmp_path):
    enrol_dir, data = tmp_path / "enrol", tmp_path / "data"
    data.mkdir()
    return enrol_dir, data, tmp_path


def good(env, fstype="ext4"):
    enrol_dir, data, tmp = env
    return dict(mounts_file=mountinfo(tmp, data, fstype), codespaces=False)


def test_enrol_then_verify_ok(env):
    enrol_dir, data, _ = env
    e = hi.enrol(enrol_dir, data)
    assert hi.verify_storage(enrol_dir, data, **good(env)) == e
    assert oct((enrol_dir / "host-signing-key.pem").stat().st_mode & 0o777) == "0o600"


def test_missing_enrolment_never_creates_identity(env):
    enrol_dir, data, _ = env
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **good(env))
    assert x.value.code == "ENROLMENT_MISSING"
    assert not enrol_dir.exists() and not (data / ".destinedfx-storage-id").exists()


@pytest.mark.parametrize("fstype", ["nfs4", "overlay", "tmpfs", "ramfs", "cifs", "fuse", "exfat", "weirdfs"])
def test_non_local_or_unknown_filesystems_refused(env, fstype):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **good(env, fstype))
    assert x.value.code == "FILESYSTEM_NOT_ALLOWED"


def test_unknown_filesystem_fails_closed(env):
    enrol_dir, data, tmp = env
    hi.enrol(enrol_dir, data)
    empty = tmp / "empty"; empty.write_text("")
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, mounts_file=str(empty), codespaces=False)
    assert x.value.code == "FILESYSTEM_UNKNOWN"


def test_codespaces_always_ephemeral(env, monkeypatch):
    enrol_dir, data, tmp = env
    hi.enrol(enrol_dir, data)
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, mounts_file=mountinfo(tmp, data, "ext4"), codespaces=True)
    assert x.value.code == "CODESPACES_IS_EPHEMERAL"
    monkeypatch.setenv("CODESPACE_NAME", "cs")
    with pytest.raises(hi.IdentityError):
        hi.verify_storage(enrol_dir, data, mounts_file=mountinfo(tmp, data, "ext4"))


def test_replaced_missing_or_malformed_marker_fails(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    marker = data / ".destinedfx-storage-id"
    original = marker.read_bytes()
    marker.write_text(json.dumps({"schema": 1, "host_id": "0" * 32, "storage_id": "1" * 32}))
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **good(env))
    assert x.value.code == "STORAGE_IDENTITY_MISMATCH"
    marker.write_text("{not json")
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **good(env))
    assert x.value.code == "STORAGE_MARKER_MALFORMED"
    marker.unlink()
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **good(env))
    assert x.value.code == "STORAGE_MARKER_MISSING"
    assert not marker.exists()  # verification never silently recreates it
    marker.write_bytes(original)
    hi.verify_storage(enrol_dir, data, **good(env))


def test_malformed_enrolment_fails(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    (enrol_dir / "host-enrolment.json").write_text('{"schema":1,"host_id":"x"}')
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **good(env))
    assert x.value.code == "ENROLMENT_MALFORMED"


def test_replacement_requires_explicit_confirmation(env):
    enrol_dir, data, _ = env
    first = hi.enrol(enrol_dir, data)
    for kwargs in ({}, {"replace": True}, {"replace": True, "replace_confirm": "yes"}, {"replace_confirm": "REPLACE-HOST-IDENTITY"}):
        with pytest.raises(hi.IdentityError) as x:
            hi.enrol(enrol_dir, data, **kwargs)
        assert x.value.code == "ENROLMENT_EXISTS_REPLACEMENT_NOT_AUTHORISED"
    assert hi.load_enrolment(enrol_dir) == first
    second = hi.enrol(enrol_dir, data, replace=True, replace_confirm="REPLACE-HOST-IDENTITY")
    assert second.host_id != first.host_id and second.fingerprint != first.fingerprint
    hi.verify_storage(enrol_dir, data, **good(env))


def test_concurrent_enrolment_creates_exactly_one_identity(env):
    enrol_dir, data, _ = env
    results, errors = [], []
    def run():
        try: results.append(hi.enrol(enrol_dir, data))
        except hi.IdentityError as e: errors.append(e.code)
    threads = [threading.Thread(target=run) for _ in range(8)]
    [t.start() for t in threads]; [t.join() for t in threads]
    assert len(results) == 1 and errors == ["ENROLMENT_EXISTS_REPLACEMENT_NOT_AUTHORISED"] * 7
    hi.verify_storage(enrol_dir, data, **good(env))


def test_statement_roundtrip_and_replay_rejected(env):
    enrol_dir, data, _ = env
    e = hi.enrol(enrol_dir, data)
    book = hi.ChallengeBook()
    challenge, _ = book.issue()
    resp = hi.signed_statement(enrol_dir, data, book, challenge, **good(env))
    st = hi.verify_statement(resp, e.public_key_spki_b64u, challenge)
    assert st["host_id"] == e.host_id and st["storage_id"] == e.storage_id and st["host_profile"] == "PERSISTENT"
    with pytest.raises(hi.IdentityError) as x:  # replay of the same challenge
        hi.signed_statement(enrol_dir, data, book, challenge, **good(env))
    assert x.value.code == "CHALLENGE_UNKNOWN_EXPIRED_OR_REUSED"


def test_unissued_and_expired_challenges_rejected(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    now = [1000.0]
    book = hi.ChallengeBook(ttl=60, clock=lambda: now[0])
    with pytest.raises(hi.IdentityError):
        hi.signed_statement(enrol_dir, data, book, hi.b64u(os.urandom(32)), **good(env))
    c, _ = book.issue(); now[0] += 61
    with pytest.raises(hi.IdentityError):
        hi.signed_statement(enrol_dir, data, book, c, **good(env))


def test_signature_checks_fail_for_wrong_key_challenge_tamper_and_staleness(env):
    enrol_dir, data, _ = env
    e = hi.enrol(enrol_dir, data)
    book = hi.ChallengeBook(); c, _ = book.issue()
    resp = hi.signed_statement(enrol_dir, data, book, c, **good(env))
    other_key, other = hi.new_enrolment_material()
    with pytest.raises(hi.IdentityError) as x:  # a new/unknown host key must not verify
        hi.verify_statement(resp, other.public_key_spki_b64u, c)
    assert x.value.code == "SIGNATURE_INVALID"
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_statement(resp, e.public_key_spki_b64u, hi.b64u(os.urandom(32)))
    assert x.value.code == "CHALLENGE_MISMATCH"
    tampered = dict(resp); payload = json.loads(hi.b64u_decode(resp["statement_b64u"]))
    payload["storage_id"] = "f" * 32
    tampered["statement_b64u"] = hi.b64u(json.dumps(payload, sort_keys=True, separators=(",", ":")).encode())
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_statement(tampered, e.public_key_spki_b64u, c)
    assert x.value.code == "SIGNATURE_INVALID"
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_statement(resp, e.public_key_spki_b64u, c, now=resp["statement"]["issued_at"] + 3600)
    assert x.value.code == "STATEMENT_STALE"


def test_attestation_reverifies_storage_at_signing_time(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    book = hi.ChallengeBook(); c, _ = book.issue()
    (data / ".destinedfx-storage-id").unlink()
    with pytest.raises(hi.IdentityError) as x:
        hi.signed_statement(enrol_dir, data, book, c, **good(env))
    assert x.value.code == "STORAGE_MARKER_MISSING"


def test_signing_key_must_match_enrolment(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    other_key, _ = hi.new_enrolment_material()
    from cryptography.hazmat.primitives import serialization as s
    (enrol_dir / "host-signing-key.pem").write_bytes(other_key.private_bytes(s.Encoding.PEM, s.PrivateFormat.PKCS8, s.NoEncryption()))
    book = hi.ChallengeBook(); c, _ = book.issue()
    with pytest.raises(hi.IdentityError) as x:
        hi.signed_statement(enrol_dir, data, book, c, **good(env))
    assert x.value.code == "SIGNING_KEY_ENROLMENT_MISMATCH"


def test_public_outputs_never_contain_private_key(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    book = hi.ChallengeBook(); c, _ = book.issue()
    blob = json.dumps([hi.public_identity(enrol_dir), hi.signed_statement(enrol_dir, data, book, c, **good(env))])
    assert "PRIVATE" not in blob and "BEGIN" not in blob


def test_challenge_book_is_bounded_and_flood_does_not_lock_out():
    book = hi.ChallengeBook()
    first, _ = book.issue()
    for _ in range(hi.MAX_OUTSTANDING_CHALLENGES):
        book.issue()
    assert len(book._issued) == hi.MAX_OUTSTANDING_CHALLENGES
    with pytest.raises(hi.IdentityError):
        book.consume(first)          # oldest was evicted
    fresh, _ = book.issue()
    book.consume(fresh)              # a new client still gets through


def failure(env, **kwargs):
    enrol_dir, data, _ = env
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(enrol_dir, data, **(kwargs or good(env)))
    return x.value.code


@pytest.mark.parametrize("breakage, code", [
    (lambda k: k.unlink(), "SIGNING_KEY_MISSING"),
    (lambda k: k.write_text("not a key"), "SIGNING_KEY_UNAVAILABLE"),
    (lambda k: os.chmod(k, 0o660), "SIGNING_KEY_WRITABLE_BY_SERVICE"),
    (lambda k: os.chmod(k, 0o604), "SIGNING_KEY_WORLD_READABLE"),
    (lambda k: (k.rename(k.with_name("real.pem")), k.symlink_to("real.pem")), "SIGNING_KEY_NOT_REGULAR"),
])
def test_broken_signing_key_blocks_persistent(env, breakage, code):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    breakage(enrol_dir / "host-signing-key.pem")
    assert failure(env) == code


def test_foreign_signing_key_blocks_persistent(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    other_key, _ = hi.new_enrolment_material()
    from cryptography.hazmat.primitives import serialization as s
    (enrol_dir / "host-signing-key.pem").write_bytes(
        other_key.private_bytes(s.Encoding.PEM, s.PrivateFormat.PKCS8, s.NoEncryption()))
    assert failure(env) == "SIGNING_KEY_ENROLMENT_MISMATCH"


def test_trust_anchors_not_owned_by_the_owner_are_refused(env, monkeypatch):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    monkeypatch.setattr(hi, "TRUSTED_OWNER_UID", os.getuid() + 1)
    assert failure(env) == "ENROLMENT_NOT_ROOT_OWNED"
    monkeypatch.setenv("HOST_ENROLMENT_REQUIRE_ROOT_OWNED", "false")   # the old bypass is gone
    assert failure(env) == "ENROLMENT_NOT_ROOT_OWNED"


@pytest.mark.skipif(os.getuid() != 0, reason="needs root to create a foreign-owned marker")
def test_service_recreated_marker_is_refused(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    marker = data / hi.MARKER_NAME
    os.chown(marker, 12345, 12345)   # what a copy written by the service account looks like
    assert failure(env) == "STORAGE_MARKER_NOT_ROOT_OWNED"


def test_marker_symlink_or_writable_marker_is_refused(env):
    enrol_dir, data, tmp = env
    hi.enrol(enrol_dir, data)
    marker = data / hi.MARKER_NAME
    os.chmod(marker, 0o666)
    assert failure(env) == "STORAGE_MARKER_WRITABLE_BY_SERVICE"
    os.chmod(marker, 0o644)
    marker.rename(tmp / "stolen")
    marker.symlink_to(tmp / "stolen")
    assert failure(env) == "STORAGE_MARKER_NOT_REGULAR"


def test_changed_filesystem_id_is_refused(env, monkeypatch):
    enrol_dir, data, _ = env
    monkeypatch.setattr(hi, "stable_filesystem_id", lambda _: "abc123")
    hi.enrol(enrol_dir, data)
    assert failure(env) == "STORAGE_FILESYSTEM_CHANGED"


def test_restrictive_umask_still_yields_service_readable_files(env):
    enrol_dir, data, _ = env
    previous = os.umask(0o077)
    try:
        hi.enrol(enrol_dir, data, key_group_gid=os.getgid())
    finally:
        os.umask(previous)
    mode = lambda p: stat.S_IMODE(p.stat().st_mode)
    assert mode(enrol_dir) == 0o755
    assert mode(enrol_dir / "host-enrolment.json") == 0o644
    assert mode(enrol_dir / "host-signing-key.pem") == 0o640
    assert mode(data / hi.MARKER_NAME) == 0o644


def test_enrolment_protection_rejects_service_writable_and_inside_data(env):
    enrol_dir, data, _ = env
    hi.enrol(enrol_dir, data)
    os.chmod(enrol_dir / "host-enrolment.json", 0o666)
    assert failure(env) == "ENROLMENT_WRITABLE_BY_SERVICE"
    os.chmod(enrol_dir / "host-enrolment.json", 0o644)
    inside = data / "enrol"
    hi.enrol(inside, data)
    with pytest.raises(hi.IdentityError) as x:
        hi.verify_storage(inside, data, **good(env))
    assert x.value.code == "ENROLMENT_INSIDE_DATA_VOLUME"


def test_pairing_uri_requires_plain_https_and_carries_pinned_key(env):
    enrol_dir, data, _ = env
    e = hi.enrol(enrol_dir, data)
    uri = hi.pairing_uri(enrol_dir, "https://bridge.example.com:8443/ignored/path")
    assert uri.startswith("destinedfx://pair?v=1&url=https%3A%2F%2Fbridge.example.com%3A8443&host=" + e.host_id)
    assert uri.endswith("&key=" + e.public_key_spki_b64u) and "PRIVATE" not in uri
    for bad in ("http://bridge.example.com", "https://u:p@bridge.example.com", "https://b.example.com/?x=1", "ftp://x"):
        with pytest.raises(hi.IdentityError):
            hi.pairing_uri(enrol_dir, bad)

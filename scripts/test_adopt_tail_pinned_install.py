"""Tests for the owner-approved tail-pinned adopt finalizer path (no real Wine or MT5 needed)."""
import hashlib, importlib.util, json, os, pathlib, struct, subprocess, sys
import pytest

HERE = pathlib.Path(__file__).parent
LH = HERE / "linux-host"
spec = importlib.util.spec_from_file_location("completion", LH / "installer_completion.py")
C = importlib.util.module_from_spec(spec)
spec.loader.exec_module(C)
sspec = importlib.util.spec_from_file_location("stripper", LH / "strip_mt5_tail.py")
S = importlib.util.module_from_spec(sspec)
sspec.loader.exec_module(S)
TAIL = bytes.fromhex(S.TAIL_HEX)
BLOB = 0x100


def make_pe(cert_off=0x1000):
    pe = 0x80
    dirs_off = pe + 24 + 112
    head = bytearray(0x400)
    head[:2] = b"MZ"
    struct.pack_into("<I", head, 0x3C, pe)
    head[pe:pe + 4] = b"PE\0\0"
    struct.pack_into("<HHIIIHH", head, pe + 4, 0x8664, 0, 0, 0, 0, 240, 0x22)
    struct.pack_into("<H", head, pe + 24, 0x20B)
    struct.pack_into("<I", head, dirs_off - 4, 16)
    struct.pack_into("<II", head, dirs_off + 32, cert_off, BLOB)
    body = bytes(head) + b"\xAA" * (cert_off - 0x400)
    blob = struct.pack("<IHH", BLOB, 0x200, 2) + b"\x55" * (BLOB - 8)
    tailed = bytearray(body + blob + TAIL)
    struct.pack_into("<I", tailed, dirs_off + 36, BLOB + 112)
    return bytes(tailed)


@pytest.fixture
def fake_ossl(tmp_path, monkeypatch):
    b = tmp_path / "bin"
    b.mkdir()
    exe = b / "osslsigncode"
    exe.write_text(
        "#!%s\nimport sys\nd=open(sys.argv[-1],'rb').read()\n"
        "sys.exit(1) if d.endswith(bytes.fromhex(%r)) else print('Signature verification: ok\\nSubject: /O=MetaQuotes Ltd')\n"
        % (sys.executable, S.TAIL_HEX)
    )
    exe.chmod(0o755)
    monkeypatch.setenv("PATH", f"{b}:{os.environ['PATH']}")


def fixture(tmp_path):
    state = tmp_path / "state"
    state.mkdir(mode=0o700, parents=True)
    state.chmod(0o700)
    provenance = state / "mt5-installer-provenance.env"
    provenance.write_text(
        "authenticode_status=verified\nauthenticode_signer=MetaQuotes Ltd\nsetup_sha256=" + "a" * 64 + "\n",
        encoding="utf-8",
    )
    provenance.chmod(0o600)
    mt5 = tmp_path / "prefix" / "drive_c" / "Program Files" / "MetaTrader 5"
    mt5.mkdir(parents=True)
    files = {}
    for name in ("terminal", "metaeditor", "metatester"):
        path = mt5 / ("terminal64.exe" if name == "terminal" else
                      "MetaEditor64.exe" if name == "metaeditor" else "metatester64.exe")
        path.write_bytes(make_pe())
        path.chmod(0o755)
        files[name] = path
    return state, provenance, mt5, files


def test_adoption_records_the_real_nonzero_exit_and_three_stripped_hashes(tmp_path):
    state, provenance, mt5, files = fixture(tmp_path)
    manifest = state / "installer-adopted.json"
    value = C.record_adoption(manifest, provenance, files, 1,
                              {"terminal": "verified", "metaeditor": "verified", "metatester": "verified"})
    assert value["installer_exit_code"] == 1 and value["mode"] == C.ADOPT_MODE
    assert manifest.stat().st_mode & 0o777 == 0o600
    for name in C.ADOPT_FILES:
        assert value["files"][name]["signature"] == "verified"
        assert value["files"][name]["stripped_sha256"] == hashlib.sha256(
            files[name].read_bytes()[:-112]).hexdigest()
    assert C.verify_adoption(manifest, provenance, files)["tail_pin_sha256"] == C.TAIL_SHA256


def test_adoption_refuses_any_file_without_the_pinned_tail(tmp_path):
    state, provenance, mt5, files = fixture(tmp_path)
    manifest = state / "installer-adopted.json"
    files["metatester"].write_bytes(b"MZ" + b"\x00" * 2048)
    with pytest.raises(C.CompletionError):
        C.record_adoption(manifest, provenance, files, 1,
                          {"terminal": "verified", "metaeditor": "verified", "metatester": "verified"})
    assert not manifest.exists()


def test_adoption_refuses_missing_or_unverified_signature_proof(tmp_path):
    state, provenance, mt5, files = fixture(tmp_path)
    manifest = state / "installer-adopted.json"
    for proofs in (
        {"terminal": "verified", "metaeditor": "verified"},
        {"terminal": "verified", "metaeditor": "unverified", "metatester": "verified"},
    ):
        with pytest.raises(C.CompletionError):
            C.record_adoption(manifest, provenance, files, 1, proofs)
    assert not manifest.exists()


def test_verify_adoption_fails_when_a_binary_changes_or_loses_the_tail(tmp_path):
    state, provenance, mt5, files = fixture(tmp_path)
    manifest = state / "installer-adopted.json"
    C.record_adoption(manifest, provenance, files, 1,
                      {"terminal": "verified", "metaeditor": "verified", "metatester": "verified"})
    files["terminal"].write_bytes(make_pe()[:-120])
    with pytest.raises(C.CompletionError):
        C.verify_adoption(manifest, provenance, files)

    state, provenance, mt5, files = fixture(tmp_path / "b")
    manifest = state / "installer-adopted.json"
    C.record_adoption(manifest, provenance, files, 1,
                      {"terminal": "verified", "metaeditor": "verified", "metatester": "verified"})
    data = bytearray(files["metaeditor"].read_bytes())
    data[0x200] ^= 0xFF
    files["metaeditor"].write_bytes(bytes(data))
    with pytest.raises(C.CompletionError):
        C.verify_adoption(manifest, provenance, files)


def test_adoption_record_is_not_a_successful_installer_record(tmp_path):
    state, provenance, mt5, files = fixture(tmp_path)
    manifest = state / "installer-adopted.json"
    C.record_adoption(manifest, provenance, files, 1,
                      {"terminal": "verified", "metaeditor": "verified", "metatester": "verified"})
    completion = state / "installer-completed.json"
    with pytest.raises(C.CompletionError):
        C.verify_completion(manifest, provenance, files["terminal"], files["metaeditor"])
    assert not completion.exists()


def run_script(tmp_path, mt5, state, log_text, *args, extra_env=None):
    log = state / "runtime" / "installer-gui.log"
    log.parent.mkdir(parents=True, exist_ok=True)
    log.write_text(log_text, encoding="utf-8")
    env = dict(os.environ)
    env.update({
        "DESTINEDFX_CODESPACES_STATE_DIR": str(state),
        "WINEPREFIX": str(mt5.parents[2]),
        "HOME": str(tmp_path / "home"),
    })
    env.update(extra_env or {})
    return subprocess.run(
        ["bash", str(LH / "adopt-tail-pinned-install.sh"), *args],
        capture_output=True, text=True, env=env,
    )


LAST_RUN = (
    "== installer gui run\n"
    "Authenticode signer: MetaQuotes Ltd\n"
    "INFO: setup started: pid 2 at 2026-12-09T11:47:37Z (WINEDEBUG=err+all)\n"
    "INFO: setup ended: pid 2 status 1 at 2026-12-09T11:57:30Z\n"
)


def test_script_dry_run_proves_and_writes_nothing(tmp_path, fake_ossl):
    state, provenance, mt5, files = fixture(tmp_path)
    r = run_script(tmp_path, mt5, state, LAST_RUN)
    assert r.returncode == 0, r.stdout + r.stderr
    assert "REAL exit status 1" in r.stdout and "DRY RUN" in r.stdout
    assert not (state / "installer-adopted.json").exists()


def test_script_apply_writes_the_record(tmp_path, fake_ossl):
    state, provenance, mt5, files = fixture(tmp_path)
    r = run_script(tmp_path, mt5, state, LAST_RUN, "--apply")
    assert r.returncode == 0, r.stdout + r.stderr
    value = json.loads((state / "installer-adopted.json").read_text())
    assert value["installer_exit_code"] == 1
    for name in files.values():
        assert name.read_bytes().endswith(TAIL)


def test_script_refuses_exit_zero_or_no_status_line(tmp_path, fake_ossl):
    state, provenance, mt5, files = fixture(tmp_path)
    r = run_script(tmp_path, mt5, state, LAST_RUN.replace("status 1", "status 0"), "--apply")
    assert r.returncode != 0 and "exited 0" in r.stdout + r.stderr
    assert not (state / "installer-adopted.json").exists()
    r = run_script(tmp_path, mt5, state, "Authenticode signer: MetaQuotes Ltd\n", "--apply")
    assert r.returncode != 0 and "no " in r.stdout + r.stderr and "INFO: setup ended" in r.stdout + r.stderr


def test_script_refuses_a_binary_without_the_tail(tmp_path, fake_ossl):
    state, provenance, mt5, files = fixture(tmp_path)
    files["terminal"].write_bytes(files["terminal"].read_bytes()[:-112])
    r = run_script(tmp_path, mt5, state, LAST_RUN, "--apply")
    assert r.returncode != 0 and "could not be proved" in r.stdout + r.stderr
    assert not (state / "installer-adopted.json").exists()


def test_script_never_overwrites_an_existing_record(tmp_path, fake_ossl):
    state, provenance, mt5, files = fixture(tmp_path)
    existing = state / "installer-adopted.json"
    existing.write_text("{}")
    existing.chmod(0o600)
    r = run_script(tmp_path, mt5, state, LAST_RUN, "--apply")
    assert r.returncode != 0 and "already exists" in r.stdout + r.stderr
    assert existing.read_text() == "{}"

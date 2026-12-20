import hashlib, importlib.util, os, pathlib, stat, struct, subprocess, sys
import pytest
HERE = pathlib.Path(__file__).parent / "linux-host"
spec = importlib.util.spec_from_file_location("stripper", HERE / "strip_mt5_tail.py")
S = importlib.util.module_from_spec(spec); spec.loader.exec_module(S)
TAIL = bytes.fromhex(S.TAIL_HEX)
BLOB = 0x100


def make_pe(magic=0x20B, cert_off=0x1000):
    """Minimal PE with an attribute-certificate directory that ends at the file end."""
    pe = 0x80
    opt_size = 240 if magic == 0x20B else 224
    dirs_off = pe + 24 + (112 if magic == 0x20B else 96)
    head = bytearray(0x400)
    head[:2] = b"MZ"; struct.pack_into("<I", head, 0x3C, pe)
    head[pe:pe + 4] = b"PE\0\0"
    struct.pack_into("<HHIIIHH", head, pe + 4, 0x8664, 0, 0, 0, 0, opt_size, 0x22)
    struct.pack_into("<H", head, pe + 24, magic)
    struct.pack_into("<I", head, dirs_off - 4, 16)
    struct.pack_into("<II", head, dirs_off + 32, cert_off, BLOB)
    body = bytes(head) + b"\xAA" * (cert_off - 0x400)
    blob = struct.pack("<IHH", BLOB, 0x200, 2) + b"\x55" * (BLOB - 8)
    return body + blob, dirs_off + 36


def with_tail(clean, size_field):
    d = bytearray(clean + TAIL)
    struct.pack_into("<I", d, size_field, BLOB + 112)
    return bytes(d)


@pytest.fixture
def fake_ossl(tmp_path, monkeypatch):
    """osslsigncode stand-in: 'ok' only if the file does not end with the tail and is consistent."""
    b = tmp_path / "bin"; b.mkdir()
    exe = b / "osslsigncode"
    exe.write_text("#!%s\nimport sys\nd=open(sys.argv[-1],'rb').read()\n"
                   "sys.exit(1) if d.endswith(bytes.fromhex(%r)) else print('Signature verification: ok\\nSubject: /O=MetaQuotes Ltd')\n" % (sys.executable, S.TAIL_HEX))
    exe.chmod(0o755)
    monkeypatch.setenv("PATH", f"{b}:{os.environ['PATH']}")


def run(src, dst):
    return subprocess.run([sys.executable, str(HERE / "strip_mt5_tail.py"), "--input", str(src), "--output", str(dst)],
                          capture_output=True, text=True, env=os.environ)


def test_pin_self_consistent():
    assert hashlib.sha256(TAIL).hexdigest() == S.TAIL_SHA256 and len(TAIL) == 112


@pytest.mark.parametrize("magic", [0x20B, 0x10B])
def test_strip_restores_the_clean_file_and_leaves_original(tmp_path, fake_ossl, magic):
    clean, sf = make_pe(magic)
    src = tmp_path / "terminal64.exe"; src.write_bytes(with_tail(clean, sf)); before = src.read_bytes()
    dst = tmp_path / "copy.exe"
    r = run(src, dst)
    assert r.returncode == 0, r.stdout
    assert dst.read_bytes() == clean and src.read_bytes() == before
    assert not list(tmp_path.glob(".strip-*"))


def test_wrong_tail_refused(tmp_path, fake_ossl):
    clean, sf = make_pe()
    bad = bytearray(with_tail(clean, sf)); bad[-1] ^= 1
    src = tmp_path / "a.exe"; src.write_bytes(bytes(bad)); dst = tmp_path / "o.exe"
    r = run(src, dst)
    assert r.returncode == 3 and "NOT the pinned tail" in r.stdout and not dst.exists()


def test_no_tail_refused(tmp_path, fake_ossl):
    clean, _ = make_pe(); src = tmp_path / "a.exe"; src.write_bytes(clean)
    assert run(src, tmp_path / "o.exe").returncode == 3


def test_directory_not_ending_at_file_end_refused(tmp_path, fake_ossl):
    clean, sf = make_pe()
    d = bytearray(with_tail(clean, sf)); struct.pack_into("<I", d, sf, BLOB + 112 + 8)
    src = tmp_path / "a.exe"; src.write_bytes(bytes(d))
    r = run(src, tmp_path / "o.exe")
    assert r.returncode == 3 and "does not end at the file end" in r.stdout


def test_blob_length_mismatch_refused(tmp_path, fake_ossl):
    clean, sf = make_pe()
    d = bytearray(with_tail(clean, sf)); struct.pack_into("<I", d, 0x1000, BLOB + 8)
    src = tmp_path / "a.exe"; src.write_bytes(bytes(d))
    assert run(src, tmp_path / "o.exe").returncode == 3


def test_failed_verification_leaves_no_output(tmp_path, monkeypatch):
    b = tmp_path / "bin"; b.mkdir(); e = b / "osslsigncode"
    e.write_text("#!/bin/sh\necho 'Signature verification: failed'\nexit 1\n"); e.chmod(0o755)
    monkeypatch.setenv("PATH", f"{b}:{os.environ['PATH']}")
    clean, sf = make_pe(); src = tmp_path / "a.exe"; src.write_bytes(with_tail(clean, sf)); dst = tmp_path / "o.exe"
    r = run(src, dst)
    assert r.returncode == 4 and not dst.exists() and not list(tmp_path.glob(".strip-*"))


def test_missing_tool_fails_closed(tmp_path, monkeypatch):
    monkeypatch.setenv("PATH", "/usr/bin:/bin")  # real osslsigncode may exist; hide it
    clean, sf = make_pe(); src = tmp_path / "a.exe"; src.write_bytes(with_tail(clean, sf))
    if subprocess.run(["bash", "-c", "command -v osslsigncode"], env={"PATH": "/usr/bin:/bin"}).returncode == 0:
        pytest.skip("osslsigncode is installed in /usr/bin here")
    assert run(src, tmp_path / "o.exe").returncode == 4


def test_never_overwrites_or_uses_same_file(tmp_path, fake_ossl):
    clean, sf = make_pe(); src = tmp_path / "a.exe"; src.write_bytes(with_tail(clean, sf))
    ex = tmp_path / "exists.exe"; ex.write_bytes(b"keep")
    assert run(src, ex).returncode == 2 and ex.read_bytes() == b"keep"
    assert run(src, src).returncode == 2


def _real_signed_pe(tmp_path):
    import shutil
    if not (shutil.which("osslsigncode") and shutil.which("openssl")):
        pytest.skip("osslsigncode/openssl not installed")
    pe, o, opt = 0x80, 0x80 + 24, 240
    h = bytearray(0x400); h[:2] = b"MZ"; struct.pack_into("<I", h, 0x3C, pe); h[pe:pe + 4] = b"PE\0\0"
    struct.pack_into("<HHIIIHH", h, pe + 4, 0x8664, 1, 0, 0, 0, opt, 0x22)
    struct.pack_into("<H", h, o, 0x20B); struct.pack_into("<I", h, o + 16, 0x1000); struct.pack_into("<Q", h, o + 24, 0x140000000)
    struct.pack_into("<II", h, o + 32, 0x1000, 0x200); struct.pack_into("<HH", h, o + 40, 6, 0); struct.pack_into("<H", h, o + 48, 6)
    struct.pack_into("<II", h, o + 56, 0x2000, 0x200); struct.pack_into("<H", h, o + 68, 3); struct.pack_into("<I", h, o + 108, 16)
    s = o + opt; h[s:s + 8] = b".text\0\0\0"; struct.pack_into("<IIII", h, s + 8, 0x200, 0x1000, 0x200, 0x200); struct.pack_into("<I", h, s + 36, 0x60000020)
    (tmp_path / "plain.exe").write_bytes(bytes(h) + b"\x90" * 0x200)
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(tmp_path / "k.pem"), "-out", str(tmp_path / "c.pem"),
                    "-days", "2", "-subj", "/O=MetaQuotes Ltd./CN=Test"], check=True, capture_output=True)
    subprocess.run(["osslsigncode", "sign", "-certs", str(tmp_path / "c.pem"), "-key", str(tmp_path / "k.pem"),
                    "-in", str(tmp_path / "plain.exe"), "-out", str(tmp_path / "signed.exe")], check=True, capture_output=True)
    return (tmp_path / "signed.exe").read_bytes(), tmp_path / "c.pem"


def test_real_osslsigncode_roundtrip(tmp_path):
    signed, ca = _real_signed_pe(tmp_path)
    sf, off, size = S.cert_directory(signed)
    tailed = bytearray(signed + TAIL); struct.pack_into("<I", tailed, sf, size + 112)
    (tmp_path / "tailed.exe").write_bytes(bytes(tailed))
    def verify(name):
        r = subprocess.run(["osslsigncode", "verify", "-CAfile", str(ca), "-in", str(tmp_path / name)], capture_output=True, text=True)
        return r.returncode, r.stdout + r.stderr
    assert verify("signed.exe")[0] == 0
    rc, out = verify("tailed.exe")                       # the owner's symptom
    assert rc != 0 and "invalid PE checksum" in out
    assert S.strip(bytes(tailed)) == signed              # byte-identical to the signed original
    (tmp_path / "stripped.exe").write_bytes(S.strip(bytes(tailed)))
    assert verify("stripped.exe")[0] == 0

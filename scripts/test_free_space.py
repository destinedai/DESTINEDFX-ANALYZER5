import pathlib, subprocess
H = pathlib.Path(__file__).parent / "linux-host" / "wine-bin.sh"
def run(mb):
    return subprocess.run(["bash", "-c", f'source {H}; check_free_space /tmp {mb}'], capture_output=True, text=True)
def test_enough_space_passes():
    assert run(1).returncode == 0
def test_not_enough_blocks_and_lists():
    r = run(999999999)
    assert r.returncode == 1 and "BLOCKED" in r.stderr and "nothing is deleted" in r.stderr

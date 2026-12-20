import importlib.util, pathlib
p = pathlib.Path(__file__).parent / "linux-host" / "wine-setup-summary.py"
s = importlib.util.spec_from_file_location("m", p); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
def test_none_when_no_network_lines():
    out = m.summarise("handle_syscall_fault x returning to user mode ip=0000000140a0c6e6 ret=c0000005\nlast")
    assert "140a0c6e6 c0000005: 1" in out and "network lines (winhttp/wininet/secur32/...): 0\n  NONE" in out
def test_network_lines_listed():
    out = m.summarise("0020:trace:winhttp:WinHttpOpen L\"x\"\n0020:err:winhttp:foo failed")
    assert "network lines (winhttp/wininet/secur32/...): 2" in out and "WinHttpOpen" in out

import importlib.util, pathlib
p = pathlib.Path(__file__).parent / "linux-host" / "wine-ip-module.py"
s = importlib.util.spec_from_file_location("m", p); m = importlib.util.module_from_spec(s); s.loader.exec_module(m)
LOG = '''0024:trace:loaddll:build_module Loaded L"C:\\\\windows\\\\system32\\\\ntdll.dll" at 00006FFFFE5B0000: builtin
0024:trace:loaddll:build_module Loaded L"C:\\\\windows\\\\system32\\\\kernel32.dll" at 00006FFFFDA60000: builtin
0024:trace:loaddll:build_module Loaded L"Z:\\\\tmp\\\\mt5setup.exe" at 0000000140000000: native
'''
def test_ip_inside_builtin_not_setup_exe():
    hit = m.find(m.modules(LOG), 0x00006ffffda83cc4)
    assert "kernel32.dll" in hit[1][0] and hit[1][1] == "builtin"
def test_ip_in_exe():
    assert "mt5setup.exe" in m.find(m.modules(LOG), 0x140001000)[1][0]

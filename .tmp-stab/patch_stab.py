import pathlib
import sys

p = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "bridge/app.py")
s = p.read_text()
start_marker = "def wine_status():"
end_marker = "\n@app.get('/health')"
assert s.count(start_marker) == 1, s.count(start_marker)
assert s.count(end_marker) == 1, s.count(end_marker)
start = s.index(start_marker)
end = s.index(end_marker, start)
old_block = s[start:end]
assert "def wine_status" in old_block and ("wineboot" in old_block or "_wine_file_stamp" in old_block), "unexpected wine_status block"

NEW_BLOCK = '''_WINE_STATUS_CACHE = {'key': None, 'at': 0.0, 'value': None}
_WINE_STATUS_TTL_SECONDS = 30.0
_WINE_STATUS_LOCK = threading.Lock()


def _wine_file_stamp(path):
    try:
        st = os.stat(path)
        return (st.st_size, st.st_mtime_ns)
    except OSError:
        return None


def wine_status():
    """Non-secret view of Wine, the prefix and the MT5 terminal process.

    Files-only and fast (proven on real Studio): syswow64/kernel32.dll,
    system32/kernel32.dll and system.reg must exist and be non-empty,
    plus pgrep for terminal64.exe. This never runs wineboot: the old
    probe spawned wineboot.exe, rundll32 (wine.inf) and winedbg loops on
    every /health call, blocked health past the gateway timeout (504)
    and collided with the running MT5. Running wineboot stays only in
    drive.sh Step 3 and setup_wine_mt5.sh. The result is cached for at
    most 30 seconds and is re-checked when the files change.
    """
    prefix = os.getenv('WINEPREFIX', '').strip() or os.path.join(os.path.expanduser('~'), '.wine')
    wine = shutil.which('wine') or shutil.which('wine64') or ''
    syswow = os.path.join(prefix, 'drive_c', 'windows', 'syswow64', 'kernel32.dll')
    system32 = os.path.join(prefix, 'drive_c', 'windows', 'system32', 'kernel32.dll')
    system_reg = os.path.join(prefix, 'system.reg')
    stamp_syswow = _wine_file_stamp(syswow)
    stamp_system32 = _wine_file_stamp(system32)
    stamp_reg = _wine_file_stamp(system_reg)
    display = os.getenv('DISPLAY', '')
    key = (prefix, bool(wine), stamp_syswow, stamp_system32, stamp_reg, display)
    now = time.monotonic()
    with _WINE_STATUS_LOCK:
        if (_WINE_STATUS_CACHE.get('key') == key
                and _WINE_STATUS_CACHE.get('value') is not None
                and now - float(_WINE_STATUS_CACHE.get('at') or 0) < _WINE_STATUS_TTL_SECONDS):
            return dict(_WINE_STATUS_CACHE['value'])
    running = False
    try:
        found = subprocess.run(['pgrep', '-f', 'terminal64.exe'], capture_output=True, timeout=2)
        running = found.returncode == 0 and bool(found.stdout.strip())
    except (OSError, subprocess.SubprocessError):
        running = False
    syswow_ok = bool(stamp_syswow and stamp_syswow[0] > 0)
    system32_ok = bool(stamp_system32 and stamp_system32[0] > 0)
    system_reg_ok = bool(stamp_reg and stamp_reg[0] > 0)
    configured = bool(syswow_ok and system32_ok and system_reg_ok)
    problem = ''
    if not wine:
        problem = 'wine is not installed'
    elif not os.path.isdir(prefix):
        problem = 'wine prefix folder does not exist: ' + prefix
    elif not syswow_ok:
        problem = 'wine prefix broken: syswow64/kernel32.dll missing or empty (wine32 missing? error c0000135)'
    elif not system32_ok:
        problem = 'wine prefix broken: system32/kernel32.dll missing or empty'
    elif not system_reg_ok:
        problem = 'wine prefix broken: system.reg missing or empty'
    result = {'installed': bool(wine), 'prefix_present': os.path.isdir(prefix),
              'prefix_configured': configured, 'prefix_problem': problem,
              'wine32_present': bool(syswow_ok),
              'terminal_running': running, 'display': display}
    with _WINE_STATUS_LOCK:
        _WINE_STATUS_CACHE['key'] = key
        _WINE_STATUS_CACHE['at'] = now
        _WINE_STATUS_CACHE['value'] = result
    return dict(result)
'''

s = s[:start] + NEW_BLOCK + s[end:]
assert "subprocess.run([wineboot" not in s
assert "plugin" not in s[start:start + len(NEW_BLOCK)]
p.write_text(s)
print("patched", p, len(s), "new_block_lines:", NEW_BLOCK.count("\n"))

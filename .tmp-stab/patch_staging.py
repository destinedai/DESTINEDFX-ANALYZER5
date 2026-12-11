import pathlib
R = pathlib.Path('.')

def edit(path, pairs):
    p = R / path
    t = p.read_text()
    for old, new in pairs:
        assert old in t, path + ': missing: ' + old[:90]
        t = t.replace(old, new, 1)
    p.write_text(t)
    print('OK', path)

WIN_MARKER = """# --- Wine-Staging marker and detection (proven ghost fix) -----------------
WINE_STAGING_MARKER_NAME="${WINE_STAGING_MARKER_NAME:-.wine-staging}"

wine_staging_candidates() {
  local cand
  for cand in /opt/wine-staging/bin /opt/wine-staging /opt/wine-stable/bin /opt/wine-stable; do
    if [ -x "$cand/wine" ]; then
      printf '%s %s %s %s\\n' "$cand/wine" "$cand/wineboot" "$cand/winecfg" "$cand/wineboot"
      return 0
    fi
  done
  local w=""
  w="$(command -v wine-staging 2>/dev/null || true)"
  [ -n "$w" ] && [ -x "$w" ] || w="$(command -v wine 2>/dev/null || true)"
  if [ -n "$w" ] && [ -x "$w" ]; then
    local d boot
    d="$(dirname "$w")"; boot="$d/wineboot"
    [ -x "$boot" ] || boot="$w"
    printf '%s %s %s %s\\n' "$w" "$boot" "$d/winecfg" "$boot"
    return 0
  fi
  return 1
}

wine_is_staging() {
  local bin
  bin="${WINE_BIN:-}"
  if [ -z "$bin" ] || [ ! -x "$bin" ]; then bin="$(command -v wine 2>/dev/null || true)"; fi
  [ -n "$bin" ] && [ -x "$bin" ] || return 1
  case "$bin" in *staging*|*winehq*) return 0 ;; esac
  local v=""
  v="$("$bin" --version 2>/dev/null || true)"
  case "$v" in *staging*|*Staging*|*wow64*|*WoW64*) return 0 ;; esac
  return 1
}

wine_prefix_is_staging() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  [ -s "$prefix/$WINE_STAGING_MARKER_NAME" ] && return 0
  wine_is_staging && wine_prefix_ready "$prefix"
}

mark_wine_prefix_staging() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  printf 'wine-staging %s\\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" > "$prefix/$WINE_STAGING_MARKER_NAME" 2>/dev/null || true
}

wine_staging_bootcmd() {
  local _w _b _c _bc _line=""
  _line="$(wine_staging_candidates 2>/dev/null || true)"
  read -r _w _b _c _bc <<< "$_line"
  [ -n "${_b:-}" ] && [ -x "$_b" ] && { printf '%s\\n' "$_b"; return 0; }
  printf '%s\\n' wineboot
}

"""

edit('scripts/lightning/wine_prefix.sh', [
    ("# True when the 32-bit Wine build is usable:", WIN_MARKER + "# True when the 32-bit Wine build is usable:"),
    ("""wineboot_works() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  command -v wineboot >/dev/null 2>&1 || return 1
  if command -v timeout >/dev/null 2>&1; then
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" timeout 120 wineboot -u >/dev/null 2>&1
  else
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" wineboot -u >/dev/null 2>&1
  fi
}""",
     """wineboot_works() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  local bootcmd="wineboot"
  if wine_is_staging; then
    local _w _b _c _bc _line=""
    _line="$(wine_staging_candidates 2>/dev/null || true)"
    read -r _w _b _c _bc <<< "$_line"
    [ -n "${_b:-}" ] && [ -x "$_b" ] && bootcmd="$_b"
  fi
  command -v "$bootcmd" >/dev/null 2>&1 || [ -x "$bootcmd" ] || return 1
  if command -v timeout >/dev/null 2>&1; then
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" timeout 120 "$bootcmd" -u >/dev/null 2>&1
  else
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" "$bootcmd" -u >/dev/null 2>&1
  fi
}"""),
    ('timeout 300 wineboot -u > "$log" 2>&1 || return 1',
     'timeout 300 "$(wine_staging_bootcmd "$prefix")" -u > "$log" 2>&1 || return 1'),
    ("""  wine_prefix_ready "$prefix"
}

# Print a plain, actionable reason""",
     """  if wine_is_staging; then mark_wine_prefix_staging "$prefix"; fi
  wine_prefix_ready "$prefix"
}

# Print a plain, actionable reason"""),
    ("""  printf 'wineboot cannot run on prefix %s (it fails before creating the files). Run ./drive.sh; it will back it up and rebuild it by itself.\\n' "$prefix\"""",
     """  if ! wine_is_staging && ! wine_prefix_is_staging "$prefix"; then
    printf 'the Wine prefix was built with old Ubuntu wine, not wine-staging WoW64 (MT5 shows a blank window). Run ./drive.sh; it will rebuild it with wine-staging by itself.\\n'
    return 0
  fi
  printf 'wineboot cannot run on prefix %s (it fails before creating the files). Run ./drive.sh; it will back it up and rebuild it by itself.\\n' "$prefix\""""),
])

ENSURE = pathlib.Path('.tmp-stab/ensure_block.sh').read_text()
edit('scripts/lightning/setup_wine_mt5.sh', [
    ("""PACKAGES=(
  wine64 wine32 winetricks cabextract winbind
  xvfb x11-utils xdotool
  libgl1 libglx-mesa0 libegl1
)""",
     """PACKAGES=(
  xvfb x11-utils xdotool imagemagick
  libgl1 libglx-mesa0 libegl1
  software-properties-common gnupg cabextract winbind
)
""" + ENSURE),
    ("""    # FIX (real Studio root cause): add the i386 architecture BEFORE any
    # apt install. Adding it after made "wine32" unresolvable, so the
    # 32-bit Wine part was silently missing and every fresh prefix came
    # out without syswow64/kernel32.dll (wineboot: c0000135).
    $SUDO dpkg --add-architecture i386 || true
    $SUDO apt-get update -y
    DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "${missing[@]}"
    # wine32 must really be there now; never swallow this failure.
    if ! dpkg -s wine32:i386 >/dev/null 2>&1 && ! dpkg -s wine32 >/dev/null 2>&1; then
      echo "ERROR: wine32:i386 did not install. The 32-bit Wine part is required for MT5." >&2
      echo "Try by hand: sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386" >&2
      exit 1
    fi""",
     """    $SUDO dpkg --add-architecture i386 || true
    $SUDO apt-get update -y
    DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends "${missing[@]}\""""),
    ('if [ "${LIGHTNING_DRY_RUN:-0}" != "1" ] && ! command -v wine >/dev/null 2>&1; then',
     pathlib.Path('.tmp-stab/ensure_call.sh').read_text() + '\nif [ "${LIGHTNING_DRY_RUN:-0}" != "1" ] && ! command -v wine >/dev/null 2>&1; then'),
    ("""WINEBOOT_LOG="$ROOT/.data/logs/wineboot.log"
if wine_prefix_ok "$WINEPREFIX"; then
  echo "OK: Wine prefix already works (syswow64/kernel32.dll present, wineboot runs)."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ]; then""",
     """WINEBOOT_LOG="$ROOT/.data/logs/wineboot.log"
if wine_prefix_ready "$WINEPREFIX" && wine_prefix_is_staging "$WINEPREFIX"; then
  echo "OK: Wine prefix already works with wine-staging (syswow64/kernel32.dll present, staging marker present)."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ] && wine_prefix_ready "$WINEPREFIX" && ! wine_prefix_is_staging "$WINEPREFIX"; then
  echo "Wine prefix was built with old Ubuntu wine, not wine-staging WoW64 (MT5 blank window). Backing it up and rebuilding with staging."
  if ! repair_wine_prefix "$WINEPREFIX" "$WINEBOOT_LOG"; then
    echo "ERROR: the staging prefix could not be rebuilt automatically." >&2
    tail -n 20 "$WINEBOOT_LOG" >&2 || true
    exit 1
  fi
  mark_wine_prefix_staging "$WINEPREFIX"
  echo "OK: Wine prefix rebuilt with wine-staging. MT5 will be installed into it now."
elif [ -n "$(ls -A "$WINEPREFIX" 2>/dev/null)" ]; then"""),
    ('WINEPREFIX="$WINEPREFIX" WINEARCH="$WINEARCH" wineboot -u > "$WINEBOOT_LOG" 2>&1',
     "WINEPREFIX=\"$WINEPREFIX\" WINEARCH=\"$WINEARCH\" WINEDLLOVERRIDES='mscoree,mshtml=' timeout 300 \"$STAGING_WINEBOOT\" -u > \"$WINEBOOT_LOG\" 2>&1"),
    ('  echo "OK: Wine prefix built (syswow64/kernel32.dll present)."',
     '  mark_wine_prefix_staging "$WINEPREFIX"\n  echo "OK: Wine prefix built with wine-staging (syswow64/kernel32.dll present)."'),
    ('export WINEDLLOVERRIDES="mscoree,mshtml="',
     'export WINEDLLOVERRIDES="mscoree,mshtml="\n' + pathlib.Path('.tmp-stab/winetricks_block.sh').read_text()),
    ("""if [ -f "$TERMINAL" ]; then
  echo "MT5 installed."
  echo "Start it with: ./scripts/lightning/start_mt5.sh"
  exit 0""",
     pathlib.Path('.tmp-stab/verify_block.sh').read_text() + """
if [ -f "$TERMINAL" ]; then
  echo "MT5 installed."
  verify_mt5_window ":1"
  echo "Start it with: ./scripts/lightning/start_mt5.sh"
  exit 0"""),
])

WINDOW_BLOCK = pathlib.Path('.tmp-stab/window_block.txt').read_text()
edit('scripts/lightning/start_mt5.sh', [
    ('echo "Fix: run ./drive.sh (it installs wine32:i386 first,',
     'echo "Fix: run ./drive.sh (it installs WineHQ staging WoW64 first,'),
    ("""if command -v xdotool >/dev/null 2>&1; then
  mt5_seen_window=""
  for _ in $(seq 1 30); do
    if DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' >/dev/null 2>&1; then
      mt5_seen_window=1
      break
    fi
    sleep 1
  done
  if [ -z "$mt5_seen_window" ]; then
    echo "ERROR: MT5 started no window in 30s on $DISPLAY. Last log lines:" >&2
    tail -n 30 "$ROOT/.data/logs/mt5.log" >&2 || true
    pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
    exit 1
  fi
  DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' windowactivate >/dev/null 2>&1 || true
else
  sleep 5
fi""",
     WINDOW_BLOCK.replace('LOGF', '$ROOT/.data/logs/mt5.log')),
])

edit('scripts/lightning/mt5_login.sh', [
    ('echo "Fix: run ./drive.sh (it installs wine32:i386 first,',
     'echo "Fix: run ./drive.sh (it installs WineHQ staging WoW64 first,'),
    ("""mt5_seen_window=""
if command -v xdotool >/dev/null 2>&1; then
  for _ in $(seq 1 30); do
    if DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' >/dev/null 2>&1; then
      mt5_seen_window=1
      break
    fi
    sleep 1
  done
  if [ -n "$mt5_seen_window" ] && [ "$_" -ge 25 ]; then
    DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' windowactivate >/dev/null 2>&1 || true
  fi
  if [ -z "$mt5_seen_window" ]; then
    echo "ERROR: MT5 started no window in 30s (no ghost process left running). Last log lines:" >&2
    tail -n 30 "$DATA/logs/mt5.log" >&2 || true
    pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
    exit 1
  fi
  DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' windowactivate >/dev/null 2>&1 || true
fi""",
     'mt5_seen_window=""\nmt5_window_id=""\n' + WINDOW_BLOCK.replace('LOGF', '$DATA/logs/mt5.log').replace("on $DISPLAY", "").replace('echo "ERROR: MT5 started no window in 30s .', 'echo "ERROR: MT5 started no window in 30s (no ghost process left running).')),
])

edit('drive.sh', [
    ('|| ! wine_prefix_ok "$WINEPREFIX_PATH" || [ ! -f "$MT5_TERMINAL" ]',
     '|| ! wine_prefix_ok "$WINEPREFIX_PATH" || ! wine_prefix_is_staging "$WINEPREFIX_PATH" || [ ! -f "$MT5_TERMINAL" ]'),
    ("""    "$ROOT/scripts/lightning/setup_wine_mt5.sh" || warn "MT5 setup did not finish; see .data/logs/mt5-install.log"""",
     """    if [ "${FORCE_SETUP:-0}" != "1" ] && wine_prefix_ready "$WINEPREFIX_PATH" && ! wine_prefix_is_staging "$WINEPREFIX_PATH"; then
      warn "Wine prefix is not wine-staging WoW64 (MT5 blank window). setup_wine_mt5.sh will rebuild it with staging."
    fi
    "$ROOT/scripts/lightning/setup_wine_mt5.sh" || warn "MT5 setup did not finish; see .data/logs/mt5-install.log""""),
    ('if wine_prefix_ok "$WINEPREFIX_PATH" && [ -f "$MT5_TERMINAL" ]',
     'if wine_prefix_ok "$WINEPREFIX_PATH" && wine_prefix_is_staging "$WINEPREFIX_PATH" && [ -f "$MT5_TERMINAL" ]'),
    ('ok "Wine check passed: wine32 present, syswow64/kernel32.dll present, wineboot runs, MT5 terminal present"',
     'ok "Wine check passed: wine-staging WoW64, syswow64/kernel32.dll present, wineboot runs, MT5 terminal present"'),
])

edit('bridge/app.py', [
    ("""    display = os.getenv('DISPLAY', '')
    key = (prefix, bool(wine), stamp_syswow, stamp_system32, stamp_reg, display)""",
     """    display = os.getenv('DISPLAY', '')
    staging_marker = os.path.join(prefix, '.wine-staging')
    stamp_staging = _wine_file_stamp(staging_marker)
    key = (prefix, bool(wine), wine, stamp_syswow, stamp_system32, stamp_reg, display, stamp_staging)"""),
    ("""    result = {'installed': bool(wine), 'prefix_present': os.path.isdir(prefix),
              'prefix_configured': configured, 'prefix_problem': problem,
              'wine32_present': bool(syswow_ok),
              'terminal_running': running, 'display': display}""",
     """    staging_version = ''
    if wine:
        try:
            got = subprocess.run([wine, '--version'], capture_output=True, text=True, timeout=2)
            staging_version = (got.stdout or '').strip()
        except (OSError, subprocess.SubprocessError):
            staging_version = ''
    wine_low = wine.lower()
    ver_low = staging_version.lower()
    is_staging = bool(stamp_staging and stamp_staging[0] > 0)
    if not is_staging:
        is_staging = bool(staging_version and ('staging' in wine_low or 'winehq' in wine_low
                           or 'staging' in ver_low or 'wow64' in ver_low))
    result = {'installed': bool(wine), 'prefix_present': os.path.isdir(prefix),
              'prefix_configured': configured, 'prefix_problem': problem,
              'wine32_present': bool(syswow_ok),
              'wine_staging': is_staging, 'wine_version': staging_version,
              'terminal_running': running, 'display': display}"""),
])

tp = R / 'bridge/test_wine_prefix_status.py'
tt = tp.read_text()
assert 'wine_staging' not in tt
tp.write_text(tt.rstrip() + '\n' + pathlib.Path('.tmp-stab/staging_tests.py').read_text())
print('PATCH OK')

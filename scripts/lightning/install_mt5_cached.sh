#!/usr/bin/env bash
# DESTINEDFX one-shot MT5 install on Lightning (Linux + Wine).
# It reuses the installer already on disk and never waits on a Wine download.
#   1 stop every stuck Wine/MT5 process
#   2 find the cached .exe (real size + MZ header) in .data/cache or .data/downloads
#   3 run it in Wine on a live display, bounded, with dialogs auto-accepted
#   4 put terminal64.exe in  C:\Program Files\MetaTrader 5
#   5 verify the file, copy a Deriv server list if one is on disk, print PASS/FAIL
set -uo pipefail

say() { printf '%s\n' "$*"; }
die() { say ""; say "FAIL: $*"; exit 1; }

# ---------- repo root ----------
find_root() {
  local d
  d="$(pwd)"
  while [ "$d" != "/" ]; do
    [ -f "$d/scripts/lightning/setup_broker_mt5.sh" ] && { printf '%s\n' "$d"; return 0; }
    d="$(dirname "$d")"
  done
  for d in /teamspace/studios/*/* /home/*/* "$HOME"; do
    [ -f "$d/scripts/lightning/setup_broker_mt5.sh" ] && { printf '%s\n' "$d"; return 0; }
  done
  return 1
}
ROOT="$(find_root || true)"
[ -n "$ROOT" ] || die "Start this from the DESTINEDFX folder (the one that has drivesh)."
cd "$ROOT" || die "cannot enter $ROOT"

export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
LOGS="$ROOT/.data/logs"; CACHE="$ROOT/.data/cache"; DL="$ROOT/.data/downloads"
mkdir -p "$LOGS" "$CACHE" "$DL" 2>/dev/null || true
LOG="$LOGS/mt5-cached-install.log"; ILOG="$LOGS/mt5-wine.log"
: > "$LOG"
exec > >(tee -a "$LOG") 2>&1
SUDO=""; [ "$(id -u)" -ne 0 ] && command -v sudo >/dev/null 2>&1 && SUDO="sudo"

say "Repo:   $ROOT"
say "Prefix: $WINEPREFIX"
say "Log:    $LOG"

# ---------- 0. fix the repo code: reuse the cache, not the network ----------
# The old fetch_file asked the link for HTTP 200 first and never looked in
# .data/cache, so a valid 23 MB file was ignored and both methods said
# "not run". This adds the cache check so a later ./drivesh also works.
patch_repo() {
  local p="$ROOT/scripts/lightning/setup_broker_mt5.sh"
  [ -f "$p" ] || return 0
  grep -q 'reuse_cached_file' "$p" 2>/dev/null && { say "0/6 Code fix: already in place."; return 0; }
  cp -f "$p" "$p.bak-cachefix" 2>/dev/null || true
  python3 - "$p" <<'PY' || true
import sys
p = sys.argv[1]
s = open(p, encoding='utf-8').read()
if 'reuse_cached_file' in s:
    sys.exit(0)
a = 'mkdir -p "$DOWNLOADS" "$LOGS" "$ROOT/.data/run"'
if a not in s:
    sys.exit(0)
s = s.replace(a, a + '\nCACHE="$ROOT/.data/cache"\nmkdir -p "$CACHE" 2>/dev/null || true', 1)
fn = '''# Reuse an installer that is already on disk. A good cached file is never
# downloaded again; the network probe is only a fallback.
reuse_cached_file() {
  local dest="$1" want_exe="${2:-0}" src size
  for src in "$dest" "$CACHE/$(basename "$dest")"; do
    [ -s "$src" ] || continue
    size="$(stat -c%s "$src" 2>/dev/null || echo 0)"
    case "$size" in ''|*[!0-9]*) continue ;; esac
    [ "$size" -ge 1000000 ] || continue
    if [ "$want_exe" = "1" ] && ! head -c 2 "$src" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
      continue
    fi
    if [ "$src" != "$dest" ]; then cp -f "$src" "$dest" 2>/dev/null || continue; fi
    say "OK: reusing the installer already on disk: $src ($(bytes_mb "$size") MB). No download."
    return 0
  done
  return 1
}

'''
b = '# Download one file with the numbers, then prove it is a real executable.\nfetch_file() {'
if b not in s:
    sys.exit(0)
s = s.replace(b, fn + b, 1)
c = '  local url="$1" dest="$2" want_exe="$3" code clen ctype part size kind\n'
s = s.replace(c, c + '  reuse_cached_file "$dest" "$want_exe" && return 0\n', 1)
open(p, 'w', encoding='utf-8').write(s)
PY
  if grep -q 'reuse_cached_file' "$p" 2>/dev/null && bash -n "$p" 2>/dev/null; then
    say "0/6 Code fix: $p now reuses a cached installer."
  else
    [ -f "$p.bak-cachefix" ] && cp -f "$p.bak-cachefix" "$p" 2>/dev/null || true
    say "0/6 Code fix: not applied; the install below still uses the cached file."
  fi
}
patch_repo
say ""

# ---------- 1. kill what is stuck ----------
# Kill a matching process, but never this script or any shell above it.
# A plain pkill -f can match the command line that started us and kill the run.
kill_safe() {
  local pat="$1" pid skip=" $$ "
  pid="$PPID"
  while [ -n "$pid" ] && [ "$pid" != "0" ] && [ "$pid" != "1" ]; do
    skip="$skip$pid "
    pid="$(ps -o ppid= -p "$pid" 2>/dev/null | tr -d ' ')"
  done
  for pid in $(pgrep -f "$pat" 2>/dev/null); do
    case "$skip" in *" $pid "*) continue ;; esac
    kill -9 "$pid" 2>/dev/null || true
  done
}

say "1/6 Stopping stuck Wine and MT5 processes ..."
kill_safe 'mt5setup\.exe|deriv5setup\.exe|terminal64\.exe|metaeditor64\.exe|wine_net_proxy\.py'
kill_safe 'wineserver -k'
sleep 1
pkill -9 -x wineserver 2>/dev/null || true
sleep 1
pkill -9 -x wineserver 2>/dev/null || true
rm -f "$WINEPREFIX"/*.lock 2>/dev/null || true
rm -rf "/tmp/.wine-$(id -u)" 2>/dev/null || true
say "    ok: no stuck Wine/MT5 process is left."

# ---------- 2. wine + display ----------
WINE=""
for w in /opt/wine-staging/bin/wine /usr/bin/wine64 /usr/local/bin/wine /usr/bin/wine; do
  [ -x "$w" ] || continue
  case "$("$w" --version 2>/dev/null)" in *staging*) WINE="$w"; break ;; esac
done
if [ -z "$WINE" ]; then
  for w in /opt/wine-staging/bin/wine /usr/bin/wine64 /usr/bin/wine; do
    [ -x "$w" ] && { WINE="$w"; break; }
  done
fi
[ -n "$WINE" ] || die "No Wine found. Run ./drivesh once first so WineHQ staging is installed."
export WINE
say "    wine: $WINE ($("$WINE" --version 2>/dev/null || echo unknown))"

if [ -n "${DISPLAY:-}" ] && xdpyinfo >/dev/null 2>&1; then
  say "    display: $DISPLAY (alive)"
else
  command -v Xvfb >/dev/null 2>&1 || { say "    installing Xvfb ..."; $SUDO apt-get install -y -qq xvfb >/dev/null 2>&1 || true; }
  command -v Xvfb >/dev/null 2>&1 || die "No X display and no Xvfb. Install xvfb first."
  pgrep -f 'Xvfb :91' >/dev/null 2>&1 || (Xvfb :91 -screen 0 1280x1024x24 >/dev/null 2>&1 &)
  sleep 2
  export DISPLAY=:91
  say "    display: :91 (Xvfb started)"
fi

# 32-bit TLS: the proven cause of an installer download stuck at 0.0 MB.
if ! dpkg -s libgnutls30t64:i386 >/dev/null 2>&1 && ! dpkg -s libgnutls30:i386 >/dev/null 2>&1; then
  say "    adding 32-bit TLS for Wine ..."
  timeout 180 $SUDO apt-get install -y -qq libgnutls30t64:i386 >/dev/null 2>&1 \
    || timeout 180 $SUDO apt-get install -y -qq libgnutls30:i386 >/dev/null 2>&1 || true
fi

# ---------- 3. prefix and registry ----------
say ""
say "2/6 Checking the Wine prefix ..."
if [ ! -s "$WINEPREFIX/drive_c/windows/system32/rundll32.exe" ]; then
  say "    prefix is missing or empty; building it now ..."
  mkdir -p "$WINEPREFIX"
  timeout 300 env WINEPREFIX="$WINEPREFIX" WINEARCH="$WINEARCH" WINEDEBUG=-all "$WINE" wineboot -u >/dev/null 2>&1 || true
fi
[ -s "$WINEPREFIX/drive_c/windows/system32/rundll32.exe" ] || die "The Wine prefix did not build. Log: $LOGS/wineboot.log"

wreg() { timeout 60 env WINEPREFIX="$WINEPREFIX" WINEDEBUG=-all "$WINE" reg "$@" >/dev/null 2>&1 || true; }
wreg add 'HKCU\Software\Wine' /v Version /d win10 /f
wreg add 'HKCU\Environment' /v TEMP /d 'C:\windows\temp' /f
wreg add 'HKCU\Environment' /v TMP /d 'C:\windows\temp' /f
# A dead proxy left by an old run is worse than no proxy at all.
wreg delete 'HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings' /v ProxyEnable /f
wreg delete 'HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings' /v ProxyServer /f
mkdir -p "$WINEPREFIX/drive_c/windows/temp"
say "    ok: win10, fast TEMP, no stale proxy."
say "    disk: $(df -h "$WINEPREFIX" 2>/dev/null | awk 'NR==2 {print $4" free on "$6}')"

# ---------- 4. cached installer ----------
say ""
say "3/6 Looking for the installer already on disk ..."
valid_exe() {
  local f="$1" min="${2:-3000000}" sz
  [ -f "$f" ] || return 1
  sz="$(stat -c%s "$f" 2>/dev/null || echo 0)"
  case "$sz" in ''|*[!0-9]*) return 1 ;; esac
  [ "$sz" -ge "$min" ] || return 1
  head -c 2 "$f" 2>/dev/null | od -An -c | grep -q 'M   Z'
}
INSTALLER=""; KIND=""
for c in "$CACHE/deriv5setup.exe" "$CACHE/deriv-mt5setup.exe" "$CACHE/broker5setup.exe" \
         "$DL/deriv5setup.exe" "$ROOT/.data/deriv/deriv5setup.exe"; do
  valid_exe "$c" 4000000 && { INSTALLER="$c"; KIND="DERIV branded"; break; }
done
if [ -z "$INSTALLER" ]; then
  for c in "$CACHE/mt5setup.exe" "$DL/mt5setup.exe" "$CACHE/mt5setup (1).exe" "$HOME/.cache/mt5setup.exe"; do
    valid_exe "$c" 15000000 && { INSTALLER="$c"; KIND="MetaQuotes full"; break; }
  done
fi
if [ -z "$INSTALLER" ]; then
  c="$(find "$CACHE" "$DL" -maxdepth 2 -type f -iname '*.exe' -size +15M 2>/dev/null | head -1)"
  [ -n "$c" ] && valid_exe "$c" 15000000 && { INSTALLER="$c"; KIND="cached"; }
fi
[ -n "$INSTALLER" ] || die "No cached installer in $CACHE or $DL. Put mt5setup.exe (23 MB) or deriv5setup.exe (5 MB) in $CACHE."
say "    using: $INSTALLER"
say "    size:  $(du -h "$INSTALLER" | cut -f1)  type: $(file -b "$INSTALLER" 2>/dev/null || echo unknown)  ($KIND)"
say "    no download will run."

DEST="$WINEPREFIX/drive_c/Program Files/MetaTrader 5"
TERM_EXE="$DEST/terminal64.exe"
TARGET_WIN='C:\Program Files\MetaTrader 5'
: > "$ILOG"

find_terminal() {
  [ -s "$TERM_EXE" ] && { printf '%s\n' "$TERM_EXE"; return 0; }
  find "$WINEPREFIX/drive_c" -maxdepth 7 -name terminal64.exe -type f 2>/dev/null | head -1
}

run_once() {
  local limit="$1"; shift
  local t0 pid n=0 found=0
  t0="$(date +%s)"
  ( export WINEPREFIX DISPLAY TMPDIR=/tmp WINEDEBUG=-all WINEDLLOVERRIDES='mscoree,mshtml='
    "$WINE" "$INSTALLER" "$@" ) >> "$ILOG" 2>&1 &
  pid=$!
  say "    installer pid $pid, flags: $*, limit ${limit}s"
  while kill -0 "$pid" 2>/dev/null; do
    sleep 3
    n=$((n + 1))
    if [ -n "$(find_terminal)" ]; then found=1; break; fi
    [ $(( $(date +%s) - t0 )) -ge "$limit" ] && break
    if [ $((n % 2)) -eq 0 ] && command -v xdotool >/dev/null 2>&1; then
      xdotool key --clearmodifiers Return >/dev/null 2>&1 || true
    fi
    if [ $((n % 10)) -eq 0 ]; then
      say "    ... $(( $(date +%s) - t0 ))s, Program Files $(du -sm "$WINEPREFIX/drive_c/Program Files" 2>/dev/null | cut -f1) MB"
    fi
  done
  if [ "$found" = "1" ] && kill -0 "$pid" 2>/dev/null; then
    say "    terminal64.exe appeared; giving it 20 s to finish."
    for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
  fi
  if kill -0 "$pid" 2>/dev/null; then
    say "    stopping the installer (it did not exit by itself)."
    kill "$pid" 2>/dev/null || true
    sleep 2
    kill -9 "$pid" 2>/dev/null || true
  fi
  wait "$pid" 2>/dev/null || true
  sleep 1
  [ -n "$(find_terminal)" ]
}

say ""
say "4/6 Installing with Wine ..."
say "    == attempt 1: silent (/auto) =="
run_once 300 /auto "/path:$TARGET_WIN" /norestart || {
  say "    attempt 1 did not finish. Last 12 log lines:"
  tail -n 12 "$ILOG" 2>/dev/null | sed 's/^/      /'
  say ""
  say "    == attempt 2: normal wizard, Enter pressed for you =="
  run_once 420 "/path:$TARGET_WIN" /norestart || true
}

FOUND="$(find_terminal || true)"
[ -n "$FOUND" ] || { say ""; say "    last 30 installer log lines:"; tail -n 30 "$ILOG" 2>/dev/null | sed 's/^/      /'; die "terminal64.exe was not installed. Log: $ILOG"; }

if [ "$FOUND" != "$TERM_EXE" ]; then
  say "    installer wrote $FOUND"
  say "    copying it to C:\\Program Files\\MetaTrader 5 ..."
  mkdir -p "$DEST"
  cp -a "$(dirname "$FOUND")"/. "$DEST"/ 2>/dev/null || true
fi
[ -s "$TERM_EXE" ] || die "terminal64.exe is still missing after the copy. Log: $ILOG"

# ---------- 5. Deriv server list, from disk only ----------
say ""
say "5/6 Server list ..."
if [ ! -s "$DEST/config/servers.dat" ]; then
  mkdir -p "$DEST/config"
  while IFS= read -r s; do
    [ -s "$s" ] || continue
    if strings -a "$s" 2>/dev/null | grep -qi 'deriv' || strings -e l "$s" 2>/dev/null | grep -qi 'deriv'; then
      cp -f "$s" "$DEST/config/servers.dat" && { say "    copied a Deriv server list from $s"; break; }
    fi
  done <<EOF
$( for f in "$ROOT/.data/deriv/servers.dat" "$ROOT/scripts/lightning/deriv-servers.dat"; do [ -f "$f" ] && printf '%s\n' "$f"; done; find "$WINEPREFIX/drive_c" -name servers.dat -type f 2>/dev/null )
EOF
fi
# The terminal stays in C:\Program Files\MetaTrader 5 on purpose. The broker
# rename helper is not run here: it would move the folder away from the path
# that is checked below.

# ---------- 6. verify ----------
# Re-resolve in case the installer wrote the files late.
if [ ! -s "$TERM_EXE" ]; then
  F2="$(find_terminal || true)"
  if [ -n "$F2" ]; then TERM_EXE="$F2"; DEST="$(dirname "$F2")"; fi
fi
SIZE="$(stat -c%s "$TERM_EXE" 2>/dev/null || echo 0)"
say ""
say "6/6 Verification"
say "    file: $TERM_EXE"
say "    size: $SIZE bytes ($(du -h "$TERM_EXE" 2>/dev/null | cut -f1))"
say "    type: $(file -b "$TERM_EXE" 2>/dev/null || echo unknown)"
[ "$SIZE" -gt 1000000 ] || die "terminal64.exe is only $SIZE bytes, so the install is not complete. Log: $ILOG"
if [ -s "$DEST/config/servers.dat" ]; then
  say "    servers.dat: present"
  { strings -e l "$DEST/config/servers.dat" 2>/dev/null; strings -a "$DEST/config/servers.dat" 2>/dev/null; } | head -4 | sed 's/^/      /'
else
  say "    servers.dat: not there yet (the login step adds it)"
fi
say ""
say "PASS: MT5 is installed: $TERM_EXE"
say "Log: $LOG"

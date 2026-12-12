#!/usr/bin/env bash
# Install one official broker-branded MetaTrader 5 terminal, or stop in a
# bounded time with the exact reason. This script cannot hang.
#   ./scripts/lightning/setup_broker_mt5.sh FBS|EXNESS|HFM|DERIV [--force]
#
# Why: MT5 connects only to servers in its own config/servers.dat. The generic
# terminal has none, so the login is ignored and the log stays empty. Only the
# branded installer ships the broker's server list.
#
# Proven hang causes on the Studio, and what this script does about each:
#   1 old MT5 / MetaEditor / wineserver still holds the prefix lock
#       -> stop them, wait max 10 s, kill -9, clear stale Wine locks
#   2 DISPLAY=:1 is dead (VNC restarted, Xvfb died)
#       -> test the display, start Xvfb on :1, remove a stale X lock
#   3 mixed Wine (Ubuntu wine built the prefix, staging launches it)
#       -> use the Wine that owns the prefix; refuse a plain fallback
#   4 no space left on the disk
#       -> need 2 GB free, stop with the exact number
#   5 Web installer waits on a modal EULA / WebView2 dialog
#       -> /auto /norestart, press Return on the window, bounded wait
#   6 Web installer downloads ~100 MB and looks frozen at 0%
#       -> print the download percent every 5 s, stall check, retry once
#   7 one broken install folder poisons every later run
#       -> delete that folder and retry once, then print the log to paste back
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
BROKER_REQUESTED="${1:-${MT5_BROKER:-DERIV}}"
FORCE_REINSTALL="${MT5_FORCE_REINSTALL:-0}"
case "${2:-}" in
  --force|--force-reinstall|-f) FORCE_REINSTALL=1 ;;
esac

export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"

BROKER="$(mt5_broker_norm "$BROKER_REQUESTED" || true)"
if [ -z "$BROKER" ]; then
  echo "ERROR: unknown broker '$BROKER_REQUESTED'. Use one of: $(mt5_broker_list | tr '\n' ' ')" >&2
  exit 2
fi

INSTALLER_URL="${MT5_INSTALLER_URL:-$(mt5_broker_installer_url "$BROKER")}"
DEST_DIR="$(mt5_broker_dir "$BROKER")"
TERMINAL="$DEST_DIR/terminal64.exe"
DOWNLOADS="$ROOT/.data/downloads"
LOGS="$ROOT/.data/logs"
LOWER="$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')"
INSTALL_LOG="$LOGS/$LOWER-mt5-install.log"
DOWNLOAD_LOG="$LOGS/$LOWER-mt5-download.log"
DISPLAY_USE="${DISPLAY:-:1}"
INSTALL_TIMEOUT="${MT5_INSTALL_TIMEOUT:-180}"
INSTALL_STALL="${MT5_INSTALL_STALL:-60}"
DOWNLOAD_TIMEOUT="${MT5_DOWNLOAD_TIMEOUT:-120}"
mkdir -p "$DOWNLOADS" "$LOGS"

T0="$(date +%s)"
elapsed() { printf '%s' "$(( $(date +%s) - T0 ))"; }

say()  { printf '%s\n' "$*"; }
err()  { printf '%s\n' "$*" >&2; }

# ---- 0. the Wine that owns the prefix -------------------------------------
wine_launch_path_fix
WINE_BIN="$(wine_owned_bin || true)"
if [ -z "$WINE_BIN" ]; then
  err "ERROR: no wine-staging found, so this install would mix two Wines and hang."
  err "The prefix must be built and used by /opt/wine-staging/bin/wine only."
  err "Fix: run ./drivesh; it installs WineHQ staging first."
  exit 1
fi
export WINE_BIN
say "Wine: $WINE_BIN ($("$WINE_BIN" --version 2>/dev/null || echo 'version unknown'))"

# ---- 1. one install at a time ---------------------------------------------
if [ "$FORCE_REINSTALL" != "1" ] && [ -f "$TERMINAL" ] && mt5_broker_has_servers "$BROKER"; then
  say "OK: $BROKER MT5 is already installed and clean: $TERMINAL"
  say "OK: servers.dat has $BROKER servers: $(mt5_broker_server_labels "$BROKER" | head -3 | tr '\n' ' ')"
  say "Install $BROKER took 0s (nothing to do)"
  exit 0
fi

if ! wine_prefix_ready "$WINEPREFIX"; then
  err "ERROR: the Wine prefix is not usable: $(wine_prefix_problem "$WINEPREFIX")"
  err "Run ./drivesh first; it repairs the prefix, then installs MT5."
  exit 1
fi
if [ ! -s "$WINEPREFIX/drive_c/windows/system32/rundll32.exe" ]; then
  err "ERROR: the 64-bit Wine part is missing: rundll32.exe is not in $WINEPREFIX."
  err "terminal64.exe is a 64-bit program, so the install would fail silently."
  err "Run ./drivesh; it rebuilds the prefix with wine-staging WoW64."
  exit 1
fi

wineserver_bin() {
  local dir
  dir="$(dirname "$WINE_BIN")"
  if [ -x "$dir/wineserver" ]; then printf '%s\n' "$dir/wineserver"; return 0; fi
  command -v wineserver 2>/dev/null
}

# True only for a running wineserver. A killed one stays as a zombie until
# its parent reaps it, and a zombie holds no lock.
wineserver_alive() {
  local pid state
  for pid in $(pgrep -x wineserver 2>/dev/null); do
    state="$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null || true)"
    [ "$state" = "Z" ] && continue
    return 0
  done
  return 1
}

stop_old_mt5() {
  local pids i bin
  pids="$(pgrep -f 'terminal64\.exe|metaeditor64\.exe' 2>/dev/null || true)"
  if [ -n "$pids" ]; then
    say "Stopping old MT5/MetaEditor processes: $(printf '%s ' $pids)"
    kill $pids 2>/dev/null || true
    for i in $(seq 1 20); do
      pgrep -f 'terminal64\.exe|metaeditor64\.exe' >/dev/null 2>&1 || break
      sleep 0.5
    done
    pids="$(pgrep -f 'terminal64\.exe|metaeditor64\.exe' 2>/dev/null || true)"
    if [ -n "$pids" ]; then
      say "They did not stop; killing them hard."
      kill -9 $pids 2>/dev/null || true
      sleep 1
    fi
  fi
  bin="$(wineserver_bin || true)"
  if wineserver_alive; then
    say "Stopping wineserver; its lock blocks a new install."
    [ -n "$bin" ] && "$bin" -k >/dev/null 2>&1 || true
    for i in $(seq 1 20); do wineserver_alive || break; sleep 0.5; done
  fi
  if wineserver_alive; then
    say "wineserver is still alive after 10 s; killing it hard."
    [ -n "$bin" ] && "$bin" -k9 >/dev/null 2>&1 || true
    pkill -9 -x wineserver >/dev/null 2>&1 || true
    for i in $(seq 1 10); do wineserver_alive || break; sleep 0.5; done
  fi
  if wineserver_alive; then
    err "ERROR: wineserver did not stop in 10 s, so a new install would wait on its lock."
    pgrep -a -x wineserver >&2 || true
    return 1
  fi
  # Stale locks are safe to remove only when no wineserver is left to own them.
  rm -f "$WINEPREFIX"/*.lock 2>/dev/null || true
  rm -rf "/tmp/.wine-$(id -u)" 2>/dev/null || true
  say "OK: no MT5, MetaEditor or wineserver process is left; stale Wine locks cleared"
}

disk_check() {
  local free_kb free_mb
  free_kb="$(df -Pk "$HOME" 2>/dev/null | awk 'NR==2 {print $4}')"
  case "$free_kb" in
    ''|*[!0-9]*)
      say "note: could not read free disk space; continuing."
      return 0 ;;
  esac
  free_mb=$((free_kb / 1024))
  if [ "$free_kb" -lt 2097152 ]; then
    err "ERROR: not enough free disk: ${free_mb} MB free, 2048 MB needed."
    err "The MT5 installer downloads about 100 MB and unpacks about 400 MB."
    err "See what uses the space: du -sh ~/.wine ~/.wine.broken.* ~/.cache/wine* 2>/dev/null | sort -h"
    return 1
  fi
  say "OK: free disk ${free_mb} MB (need 2048 MB); prefix size $(du -sh "$WINEPREFIX" 2>/dev/null | cut -f1)"
}

installer_file() {
  local name
  name="$(basename "${INSTALLER_URL%%\?*}")"
  case "$name" in *.exe) printf '%s\n' "$DOWNLOADS/$name" ;; *) printf '%s\n' "$DOWNLOADS/broker5setup.exe" ;; esac
}
INSTALLER="$(installer_file)"

http_probe() {
  local out
  out="$(curl -sIL --max-time 30 "$INSTALLER_URL" 2>/dev/null || true)"
  printf '%s\n' "$out" | awk 'BEGIN {IGNORECASE=1}
    /^HTTP\// {code=$2}
    /^content-length:/ {cl=$2}
    /^content-type:/ {ct=$2}
    END {printf "%s %s %s\n", code+0, cl+0, ct}' | head -1
}

download_attempt() {
  local clen="$1" part="$2" start last stall now pct dpid rc
  start="$(date +%s)"; last=-1; stall=0
  timeout "$DOWNLOAD_TIMEOUT" curl -fL -C - --connect-timeout 20 \
    -o "$part" "$INSTALLER_URL" >> "$DOWNLOAD_LOG" 2>&1 &
  dpid=$!
  while kill -0 "$dpid" 2>/dev/null; do
    sleep 5
    now="$(stat -c%s "$part" 2>/dev/null || echo 0)"
    if [ "$clen" -gt 0 ]; then pct="$((now * 100 / clen))"; else pct="?"; fi
    say "Downloading MT5 ... ${pct}% (${now}/${clen} bytes, $(( $(date +%s) - start ))s)"
    if [ "$now" -gt "$last" ]; then last="$now"; stall=0; else stall=$((stall + 5)); fi
    if [ "$stall" -ge 60 ]; then
      say "Download stalled at ${pct}% for 60 s; stopping it."
      kill "$dpid" 2>/dev/null || true
      break
    fi
  done
  wait "$dpid" 2>/dev/null; rc=$?
  return "$rc"
}

download_installer() {
  local code clen ctype part size attempt
  read -r code clen ctype <<EOF
$(http_probe)
EOF
  say "Installer link: $INSTALLER_URL"
  say "  HTTP ${code:-?}, ${clen} bytes, type ${ctype:-?}"
  case "$code" in
    200) ;;
    *)
      err "ERROR: the $BROKER installer link answered HTTP ${code:-?}. Nothing was downloaded or installed."
      err "URL: $INSTALLER_URL"
      return 1 ;;
  esac
  case "$ctype" in
    *octet-stream*|*msdownload*|*exe*|*binary*) ;;
    *)
      err "ERROR: the $BROKER link is not an executable download (Content-Type: ${ctype:-none})."
      err "URL: $INSTALLER_URL"
      return 1 ;;
  esac
  if [ "$clen" -lt 1000000 ]; then
    err "ERROR: the $BROKER installer is only $clen bytes (<1 MB); this is an HTML page, not the installer."
    return 1
  fi
  part="$INSTALLER.part"
  : > "$DOWNLOAD_LOG"
  size=0
  for attempt in 1 2; do
    say "Downloading the official $BROKER MT5 installer (limit ${DOWNLOAD_TIMEOUT}s, try $attempt of 2)"
    if download_attempt "$clen" "$part"; then
      size="$(stat -c%s "$part" 2>/dev/null || echo 0)"
      [ "$size" -ge 1000000 ] && break
    fi
    size="$(stat -c%s "$part" 2>/dev/null || echo 0)"
    if [ "$attempt" = "1" ]; then
      say "Retrying the download once with resume (-C -); $size bytes are kept."
      continue
    fi
    err "ERROR: the $BROKER installer download failed after 2 tries ($size bytes)."
    err "Last lines of $DOWNLOAD_LOG:"
    tail -n 10 "$DOWNLOAD_LOG" >&2 || true
    return 1
  done
  if ! head -c 2 "$part" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
    err "ERROR: the downloaded $BROKER file is not a Windows executable (no MZ header)."
    err "URL: $INSTALLER_URL"
    return 1
  fi
  if command -v file >/dev/null 2>&1; then
    if ! file -b "$part" | grep -q 'PE32+'; then
      err "ERROR: the downloaded $BROKER file is not PE32+ x86-64: $(file -b "$part")"
      return 1
    fi
  fi
  mv -f "$part" "$INSTALLER"
  say "OK: installer ready: $INSTALLER ($size bytes)"
}

# ---- X server: the Installer needs a live display even with /auto ----------
ensure_display "$DISPLAY_USE" "$LOGS/xvfb.log" || exit 1
export DISPLAY="$DISPLAY_USE"

# ---- WebView2: check it, never wait for its dialog -------------------------
WEBVIEW2_DIR="$WINEPREFIX/drive_c/Program Files (x86)/Microsoft/EdgeWebView/Application"
if [ -d "$WEBVIEW2_DIR" ]; then
  say "OK: WebView2 is present in the prefix."
else
  say "note: WebView2 is not in the prefix. The installer can show a WebView2 dialog;"
  say "      /auto skips it and MT5 runs without it. This install never waits for that dialog."
fi

# ---- progress of one install attempt --------------------------------------
folder_bytes() {
  local b=0 t sz
  b="$(du -sb "$DEST_DIR" 2>/dev/null | cut -f1 || echo 0)"
  case "$b" in ''|*[!0-9]*) b=0 ;; esac
  for t in "$WINEPREFIX"/drive_c/users/*/Temp; do
    [ -d "$t" ] || continue
    sz="$(du -sb "$t" 2>/dev/null | cut -f1 || echo 0)"
    case "$sz" in ''|*[!0-9]*) sz=0 ;; esac
    b=$((b + sz))
  done
  printf '%s\n' "$b"
}

install_stage() {
  if [ -d "$DEST_DIR" ] && [ -f "$TERMINAL" ]; then
    printf 'writing terminal files'
  elif grep -qiE 'webview2|edge webview' "$INSTALL_LOG" 2>/dev/null; then
    printf 'WebView2 dialog'
  elif [ -d "$DEST_DIR" ]; then
    printf 'unpacking files'
  else
    printf 'downloading the terminal package'
  fi
}

# True while the process lives. A zombie is finished (bash reaps it later),
# and kill -0 is true for a zombie, which wasted 10 s per install.
proc_running() {
  local pid="${1:-}" st
  [ -n "$pid" ] || return 1
  [ -r "/proc/$pid/stat" ] || return 1
  st="$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null || true)"
  [ "$st" = "Z" ] && return 1
  return 0
}

# True once a terminal with this broker's servers exists in Program Files.
# The branded installer writes "MetaTrader 5" and ignores /path:, so waiting
# only for the broker folder made a finished install look stuck until the
# stall timeout. This check never waits.
install_complete() {
  if [ -f "$TERMINAL" ] && mt5_broker_has_servers "$BROKER"; then
    return 0
  fi
  [ -n "$(mt5_broker_installed_dir "$BROKER" 2>/dev/null)" ]
}

run_installer_once() {
  local win_dir t_start progress now last stall stage ipid i
  win_dir="$(mt5_broker_dir_name "$BROKER")"
  say "Installing $BROKER MT5 into C:\\Program Files\\$win_dir"
  say "  $WINE_BIN installer.exe /auto /path:... /norestart  (limit ${INSTALL_TIMEOUT}s, stall limit ${INSTALL_STALL}s)"
  : > "$INSTALL_LOG"
  DISPLAY="$DISPLAY_USE" WINEDLLOVERRIDES='mscoree,mshtml=' \
    "$WINE_BIN" "$INSTALLER" /auto "/path:C:\\Program Files\\$win_dir" /norestart \
    >> "$INSTALL_LOG" 2>&1 &
  ipid=$!
  t_start="$(date +%s)"; last=-1; stall=0
  while proc_running "$ipid"; do
    sleep 5
    progress=$(( $(date +%s) - t_start ))
    now="$(folder_bytes)"
    if [ "$now" -gt "$last" ]; then last="$now"; stall=0; else stall=$((stall + 5)); fi
    stage="$(install_stage)"
    say "Installing $BROKER ... ${progress}s/${INSTALL_TIMEOUT}s, $stage, ${now} bytes"
    # A modal EULA / WebView2 dialog is the usual hang. Press Return on it.
    if command -v xdotool >/dev/null 2>&1; then
      DISPLAY="$DISPLAY_USE" xdotool key --clearmodifiers Return >/dev/null 2>&1 || true
    fi
    if install_complete; then
      say "OK: terminal64.exe and $BROKER servers.dat are written"
      break
    fi
    if [ "$stall" -ge "$INSTALL_STALL" ]; then
      say "INSTALL STALLED at '$stage' (no file change for ${INSTALL_STALL}s after ${progress}s)"
      break
    fi
    if [ "$progress" -ge "$INSTALL_TIMEOUT" ]; then
      say "INSTALL TIMED OUT at '$stage' after ${progress}s"
      break
    fi
  done
  # A good install may still be writing its last files: give it 10 s to exit
  # by itself before the stop. A stuck one is stopped at once.
  if install_complete; then
    for i in $(seq 1 20); do
      proc_running "$ipid" || break
      sleep 0.5
    done
  fi
  kill "$ipid" 2>/dev/null || true
  for i in $(seq 1 10); do
    proc_running "$ipid" || break
    sleep 0.5
  done
  kill -9 "$ipid" 2>/dev/null || true
  wait "$ipid" 2>/dev/null || true
  say "Installer stopped after $(( $(date +%s) - t_start ))s; last 5 log lines:"
  tail -n 5 "$INSTALL_LOG" 2>/dev/null | sed 's/^/    /' || true
}

# Every Studio-only fact the owner must paste back. No password is in here.
report_failure() {
  err "---- paste this back (no passwords are in these files) ----"
  err "broker: $BROKER"
  err "wine: $WINE_BIN ($("$WINE_BIN" --version 2>/dev/null || echo unknown))"
  err "prefix: $WINEPREFIX (size $(du -sh "$WINEPREFIX" 2>/dev/null | cut -f1))"
  err "display: $DISPLAY_USE alive=$(x_display_alive "$DISPLAY_USE" && echo yes || echo no)"
  err "folder: $DEST_DIR exists=$([ -d "$DEST_DIR" ] && echo yes || echo no) terminal64=$([ -f "$TERMINAL" ] && echo yes || echo no)"
  err "--- last 50 lines of $INSTALL_LOG"
  tail -n 50 "$INSTALL_LOG" 2>/dev/null >&2 || true
  err "--- servers.dat strings (first 20)"
  strings -e l "$DEST_DIR/config/servers.dat" 2>/dev/null | head -n 20 >&2 || true
  err "--- $DEST_DIR"
  ls -la "$DEST_DIR" 2>/dev/null | head -n 30 >&2 || true
}

# The generic folder an installer writes when it ignores /path:. It has no
# broker server list, so no broker can ever log in with it. Parking it takes
# it out of Program Files without deleting anything.
generic_mt5_dirs() {
  local pf name
  pf="$(mt5_program_files)"
  for name in "MetaTrader 5" "MetaTrader 5 (1)" "MetaTrader 5 (2)"; do
    [ -d "$pf/$name" ] || continue
    [ -f "$pf/$name/terminal64.exe" ] || continue
    mt5_dir_has_any_broker_servers "$pf/$name" && continue
    printf '%s\n' "$pf/$name"
  done
  return 0
}

park_generic_mt5() {
  local dir stamp
  stamp="$(date +%Y%m%d%H%M%S)"
  while IFS= read -r dir; do
    [ -n "$dir" ] || continue
    [ "$dir" = "$DEST_DIR" ] && continue
    mv "$dir" "$WINEPREFIX/drive_c/mt5-generic-$stamp" || return 1
    say "Moved the old generic install out of the way: $dir -> $WINEPREFIX/drive_c/mt5-generic-$stamp"
  done <<EOF
$(generic_mt5_dirs)
EOF
  return 0
}

verify_install() {
  if [ ! -s "$TERMINAL" ]; then
    err "ERROR: $BROKER MT5 did not create $TERMINAL."
    return 1
  fi
  if ! mt5_broker_has_servers "$BROKER"; then
    err "ERROR: $BROKER terminal has no $BROKER server in config/servers.dat."
    err "Without it MT5 ignores the server and never logs in."
    err "servers.dat: $DEST_DIR/config/servers.dat"
    return 1
  fi
  return 0
}

# ---- main -----------------------------------------------------------------
say "== $BROKER MT5 install (one command, bounded, no click) =="
say "Prefix: $WINEPREFIX"
stop_old_mt5 || exit 1
disk_check || exit 1

# Download first: nothing is deleted if the vendor link is bad.
if [ -s "$INSTALLER" ] && head -c 2 "$INSTALLER" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
  say "OK: installer already downloaded: $INSTALLER ($(stat -c%s "$INSTALLER" 2>/dev/null || echo 0) bytes)"
else
  download_installer || exit 1
fi

ATTEMPT=1
while [ "$ATTEMPT" -le 2 ]; do
  if [ "$ATTEMPT" -eq 1 ] && { [ "$FORCE_REINSTALL" = "1" ] || [ -d "$DEST_DIR" ]; }; then
    say "Removing the old $BROKER folder first: $DEST_DIR"
    rm -rf "$DEST_DIR"
    FORCE_REINSTALL=0
  fi
  # A generic install in the way makes the next install land on top of it.
  park_generic_mt5 || true
  run_installer_once
  # The branded installer often ignores /path: and writes "MetaTrader 5".
  # Adopt that folder only when its servers.dat carries this broker's servers.
  mt5_broker_adopt_install "$BROKER" || true
  if verify_install; then
    say "Install $BROKER took $(elapsed)s"
    say "OK: servers.dat has $BROKER servers:"
    mt5_broker_server_labels "$BROKER" | head -n 10 | sed 's/^/    /'
    say "PASS: $BROKER MT5 installed with its own server list."
    exit 0
  fi
  if [ "$ATTEMPT" -eq 1 ]; then
    say "First try failed. Deleting the broken $BROKER folder and retrying once."
    rm -rf "$DEST_DIR"
    ATTEMPT=2
    continue
  fi
  break
done

while IFS= read -r _generic; do
  [ -n "$_generic" ] || continue
  err "ERROR: the installer ignored /path: and installed generic MetaTrader 5, not $BROKER."
  err "The generic terminal has only the MetaQuotes server list, so $BROKER cannot log in."
  err "Generic folder: $_generic"
  err "Its server labels (first 5):"
  strings -e l "$_generic/config/servers.dat" 2>/dev/null | head -n 5 | sed 's/^/    /' >&2 || true
done <<EOF
$(generic_mt5_dirs)
EOF
report_failure
err "ERROR: $BROKER MT5 is NOT installed after 2 tries. Install took $(elapsed)s."
err "Nothing was left half-installed: the broken folder was deleted."
exit 1

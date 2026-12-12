#!/usr/bin/env bash
# Install one official broker-branded MetaTrader 5 terminal, or stop in a
# bounded time with the exact reason. This script cannot hang and cannot loop.
#   ./scripts/lightning/setup_broker_mt5.sh FBS|EXNESS|HFM|DERIV [--force]
#
# Rules (learned from a 4+ time repeat on the Studio):
#   1 The installer runs ONCE. A failed .exe is never started a second time.
#   2 Nothing is deleted on failure: the folder, the installer and the log
#      stay on disk for diagnosis.
#   3 A broken or wrongly owned Wine prefix is backed up and rebuilt here,
#      in the same run, instead of asking the owner to run ./drive.sh again.
#   4 Every number is printed: URL, HTTP code, expected and real size in MB,
#      wine exit code, file type, disk space.
#   5 If the .exe fails, a direct terminal package is tried instead (a .zip is
#      unpacked, a full .exe is run once). The stub .exe is not retried.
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

DEST_DIR="$(mt5_broker_dir "$BROKER")"
TERMINAL="$DEST_DIR/terminal64.exe"
DOWNLOADS="$ROOT/.data/downloads"
LOGS="$ROOT/.data/logs"
LOWER="$(printf '%s' "$BROKER" | tr 'A-Z' 'a-z')"
LOG_FILE="$LOGS/$LOWER-mt5-install.log"
INSTALL_LOG="$LOGS/$LOWER-mt5-wine.log"
DISPLAY_USE="${DISPLAY:-:1}"
INSTALL_TIMEOUT="${MT5_INSTALL_TIMEOUT:-300}"
INSTALL_STALL="${MT5_INSTALL_STALL:-120}"
DOWNLOAD_TIMEOUT="${MT5_DOWNLOAD_TIMEOUT:-180}"
mkdir -p "$DOWNLOADS" "$LOGS"
: > "$LOG_FILE"

T0="$(date +%s)"
elapsed() { printf '%s' "$(( $(date +%s) - T0 ))"; }

# Every line goes to the screen and to the one install log.
say() { printf '%s\n' "$*"; printf '%s\n' "$*" >> "$LOG_FILE"; }
err() { printf '%s\n' "$*" >&2; printf '%s\n' "$*" >> "$LOG_FILE"; }

# Bytes as MB with one decimal: 1234567 -> 1.1
bytes_mb() {
  local b="${1:-0}"
  case "$b" in ''|*[!0-9]*) b=0 ;; esac
  printf '%d.%d' "$(( b / 1048576 ))" "$(( (b % 1048576) * 10 / 1048576 ))"
}

INSTALLER_URL="${MT5_INSTALLER_URL:-$(mt5_broker_installer_url "$BROKER")}"
PACKAGE_VAR="MT5_${BROKER}_PACKAGE_URL"
PACKAGE_URL="${MT5_PACKAGE_URL:-}"
if [ -z "$PACKAGE_URL" ]; then
  PACKAGE_URL="$(eval "printf '%s' \"\${${PACKAGE_VAR}:-}\"")"
fi
if [ -z "$PACKAGE_URL" ]; then
  PACKAGE_URL="$(mt5_broker_package_url "$BROKER" 2>/dev/null || true)"
fi
installer_file() {
  local name
  name="$(basename "${INSTALLER_URL%%\?*}")"
  case "$name" in *.exe) printf '%s\n' "$DOWNLOADS/$name" ;; *) printf '%s\n' "$DOWNLOADS/broker5setup.exe" ;; esac
}
INSTALLER="$(installer_file)"
WINE_RC="not run"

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
  printf 'MT5 INSTALLED - %s - %s\n' "$BROKER" "$DEST_DIR" >> "$LOG_FILE"
  exit 0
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
  say "Disk free on $(df -P "$HOME" 2>/dev/null | awk 'NR==2 {print $6}') and /tmp:"
  df -h "$HOME" /tmp 2>/dev/null | sed 's/^/    /' | while IFS= read -r l; do say "    $l"; done
  case "$free_kb" in
    ''|*[!0-9]*)
      say "note: could not read free disk space; continuing."
      return 0 ;;
  esac
  free_mb=$((free_kb / 1024))
  if [ "$free_kb" -lt 2097152 ]; then
    err "ERROR: not enough free disk: ${free_mb} MB free, 2048 MB needed."
    err "The MT5 installer downloads about 100 MB and unpacks about 400 MB."
    err "See what uses the space: du -sh ~/.wine ~/.wine.broken* ~/.cache/wine* 2>/dev/null | sort -h"
    return 1
  fi
  say "OK: free disk ${free_mb} MB (need 2048 MB); prefix size $(du -sh "$WINEPREFIX" 2>/dev/null | cut -f1)"
}

# ---- C. self-heal a broken or wrongly owned prefix, in this same run ------
heal_prefix() {
  local prefix="$WINEPREFIX" owner reason="" log stamp
  log="$LOGS/wineboot.log"
  owner="$(stat -c %u "$prefix" 2>/dev/null || echo '')"
  say "Prefix facts: whoami=$(whoami) uid=$(id -u)$([ -n "$owner" ] && printf ', prefix owner uid=%s' "$owner")"
  say "  prefix: $prefix $(du -sh "$prefix" 2>/dev/null | cut -f1)"
  [ -e "$prefix" ] && { ls -ld "$prefix" 2>/dev/null | sed 's/^/  /' | while IFS= read -r l; do say "  $l"; done; }
  if [ ! -e "$prefix" ] || [ -z "$(ls -A "$prefix" 2>/dev/null)" ]; then
    say "Prefix is empty; building it now."
  elif [ -n "$owner" ] && [ "$owner" != "$(id -u)" ]; then
    reason="the prefix is owned by uid $owner but this run is uid $(id -u)"
  elif ! wine_prefix_ready "$prefix"; then
    reason="$(wine_prefix_problem "$prefix")"
  elif ! wine_is_staging; then
    reason="the prefix was not built by wine-staging (blank MT5 window)"
  fi
  if [ -z "$reason" ] && [ -e "$prefix" ] && [ -n "$(ls -A "$prefix" 2>/dev/null)" ]; then
    say "OK: the Wine prefix is usable by this user."
    return 0
  fi
  if [ -n "$reason" ]; then
    say "Prefix is not usable: $reason"
    stamp="$(date -u '+%Y%m%d-%H%M%S')"
    if [ -e "$prefix" ]; then
      mv "$prefix" "$prefix.broken-$stamp" || {
        err "ERROR: could not move $prefix to $prefix.broken-$stamp."
        return 1; }
      say "Backed up the broken prefix: $prefix -> $prefix.broken-$stamp"
    fi
  fi
  mkdir -p "$prefix"
  if ! repair_wine_prefix "$prefix" "$log"; then
    err "ERROR: the Wine prefix could not be rebuilt."
    tail -n 20 "$log" 2>/dev/null | sed 's/^/    /' | while IFS= read -r l; do err "    $l"; done
    return 1
  fi
  say "OK: Wine prefix rebuilt with wine-staging (syswow64/kernel32.dll present)."
  say "    terminal64.exe is a 64-bit program and this prefix can run it."
  return 0
}

heal_prefix || exit 1

if [ ! -s "$WINEPREFIX/drive_c/windows/system32/rundll32.exe" ]; then
  err "ERROR: the 64-bit Wine part is missing: rundll32.exe is not in $WINEPREFIX."
  err "terminal64.exe is a 64-bit program, so the install would fail silently."
  exit 1
fi

# MT5 refuses to run on an old Windows version. A fresh prefix says Windows 7,
# which is one proven cause of a silent installer.
prepare_wine_for_installer() {
  say "Setting the Wine Windows version to win10 (MT5 needs Windows 10 or 11)."
  WINEPREFIX="$WINEPREFIX" timeout 60 "$WINE_BIN" reg add 'HKCU\Software\Wine' /v Version /t REG_SZ /d win10 /f \
    >> "$LOG_FILE" 2>&1 || say "note: could not set the Wine Windows version; continuing."
}

http_probe() {
  local url="$1"
  curl -sIL --max-time 30 "$url" 2>/dev/null | awk 'BEGIN {IGNORECASE=1}
    /^HTTP\// {code=$2}
    /^content-length:/ {cl=$2}
    /^content-type:/ {ct=$2}
    END {printf "%s %s %s\n", code+0, cl+0, ct}' | head -1
}

download_with_progress() {
  local url="$1" part="$2" clen="$3" start last stall now pct dpid rc
  start="$(date +%s)"; last=-1; stall=0
  timeout "$DOWNLOAD_TIMEOUT" curl -fL -C - --connect-timeout 20 \
    -o "$part" "$url" >> "$LOG_FILE" 2>&1 &
  dpid=$!
  while kill -0 "$dpid" 2>/dev/null; do
    sleep 5
    now="$(stat -c%s "$part" 2>/dev/null || echo 0)"
    if [ "$clen" -gt 0 ]; then pct="$(bytes_mb "$now")/$(bytes_mb "$clen") MB ($((now * 100 / clen))%)"; else pct="$(bytes_mb "$now") MB"; fi
    say "Downloading ... $pct, $(( $(date +%s) - start ))s"
    if [ "$now" -gt "$last" ]; then last="$now"; stall=0; else stall=$((stall + 5)); fi
    if [ "$stall" -ge 90 ]; then
      say "Download stalled at $(bytes_mb "$now") MB for 90 s; stopping it."
      kill "$dpid" 2>/dev/null || true
      break
    fi
  done
  wait "$dpid" 2>/dev/null; rc=$?
  return "$rc"
}

# Download one file with the numbers, then prove it is a real executable.
fetch_file() {
  local url="$1" dest="$2" want_exe="$3" code clen ctype part size
  read -r code clen ctype <<EOF
$(http_probe "$url")
EOF
  say "Link: $url"
  say "  HTTP ${code:-?}, expected size $(bytes_mb "${clen:-0}") MB (${clen:-0} bytes), type ${ctype:-?}"
  case "$code" in
    200) ;;
    *)
      err "ERROR: the link answered HTTP ${code:-?}. Nothing was downloaded."
      return 1 ;;
  esac
  part="$dest.part"
  download_with_progress "$url" "$part" "${clen:-0}" || {
    err "ERROR: the download did not finish (curl exit $?)."
    return 1; }
  size="$(stat -c%s "$part" 2>/dev/null || echo 0)"
  say "Downloaded $(bytes_mb "$size") MB ($size bytes) into $part"
  if [ "${clen:-0}" -gt 0 ] && [ "$size" -lt "$((clen * 9 / 10))" ]; then
    err "ERROR: the file is smaller than the server said: $size of $clen bytes."
    ls -lh "$part" 2>/dev/null | sed 's/^/    /' >&2 || true
    return 1
  fi
  if [ "$size" -lt 1000000 ]; then
    err "ERROR: the file is only $size bytes (<1 MB); this is an HTML page, not the package."
    return 1
  fi
  if [ "$want_exe" = "1" ]; then
    if ! head -c 2 "$part" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
      err "ERROR: the downloaded file is not a Windows executable (no MZ header)."
      say "  first bytes: $(head -c 16 "$part" 2>/dev/null | od -An -tx1 | tr -s ' ')"
      say "  file(1): $(file -b "$part" 2>/dev/null || echo 'file(1) not installed')"
      return 1
    fi
    say "OK: real Windows executable: $(file -b "$part" 2>/dev/null || echo 'file(1) not installed')"
  fi
  mv -f "$part" "$dest"
  ls -lh "$dest" 2>/dev/null | sed 's/^/    /' | while IFS= read -r l; do say "    $l"; done
  return 0
}

# ---- X server: the Installer needs a live display even with /auto ----------
ensure_display "$DISPLAY_USE" "$LOGS/xvfb.log" || exit 1
export DISPLAY="$DISPLAY_USE"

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
    printf 'downloading the terminal package inside Wine'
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
install_complete() {
  if [ -f "$TERMINAL" ] && mt5_broker_has_servers "$BROKER"; then
    return 0
  fi
  [ -n "$(mt5_broker_installed_dir "$BROKER" 2>/dev/null)" ]
}

# One install run, bounded. Prints the real stage, MB and the wine exit code.
run_installer_once() {
  local win_dir t_start progress now last stall stage ipid i rc=0 killed=0
  win_dir="$(mt5_broker_dir_name "$BROKER")"
  say "Installing $BROKER MT5 into C:\\Program Files\\$win_dir"
  say "  $WINE_BIN $(basename "$INSTALLER") /auto /path:... /norestart  (limit ${INSTALL_TIMEOUT}s, stall ${INSTALL_STALL}s)"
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
    say "Installing $BROKER ... ${progress}s/${INSTALL_TIMEOUT}s, $stage, $(bytes_mb "$now") MB"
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
  if proc_running "$ipid"; then
    # A good install may still be writing its last files: give it 10 s.
    if install_complete; then
      for i in $(seq 1 20); do proc_running "$ipid" || break; sleep 0.5; done
    fi
  fi
  if proc_running "$ipid"; then
    say "Stopping the installer; it did not exit by itself."
    kill "$ipid" 2>/dev/null || true
    for i in $(seq 1 10); do proc_running "$ipid" || break; sleep 0.5; done
    if proc_running "$ipid"; then kill -9 "$ipid" 2>/dev/null || true; fi
    killed=1
  fi
  wait "$ipid" 2>/dev/null; rc=$?
  [ "$killed" = "1" ] && rc=124
  [ "$WINE_RC" = "not run" ] && WINE_RC="$rc"
  say "Wine exit code: $rc (124 means the ${INSTALL_TIMEOUT}s limit stopped it)"
  say "Installer stopped after $(( $(date +%s) - t_start ))s; last 10 log lines:"
  tail -n 10 "$INSTALL_LOG" 2>/dev/null | sed 's/^/    /' | while IFS= read -r l; do say "    $l"; done
  return 0
}

# ---- E. real checks with the labels that were found ----------------------
seed_servers_dat() {
  local src
  for src in "$ROOT/.data/deriv/servers.dat" "$ROOT/scripts/lightning/deriv-servers.dat"; do
    [ -s "$src" ] || continue
    mkdir -p "$DEST_DIR/config"
    if cp -f "$src" "$DEST_DIR/config/servers.dat"; then
      say "Copied a known-good $BROKER servers.dat from $src"
      return 0
    fi
  done
  return 1
}

verify_install() {
  local size labels
  if [ ! -s "$TERMINAL" ]; then
    err "check: terminal64.exe is missing or empty: $TERMINAL"
    [ -d "$DEST_DIR" ] && ls -la "$DEST_DIR" 2>/dev/null | head -n 10 | sed 's/^/    /' | while IFS= read -r l; do err "    $l"; done
    return 1
  fi
  size="$(stat -c%s "$TERMINAL" 2>/dev/null || echo 0)"
  say "check: terminal64.exe present, $size bytes ($(bytes_mb "$size") MB), type: $(file -b "$TERMINAL" 2>/dev/null || echo unknown)"
  if ! mt5_broker_has_servers "$BROKER"; then
    labels="$(strings -e l "$DEST_DIR/config/servers.dat" 2>/dev/null | head -n 20 | tr '\n' ' ')"
    err "check: config/servers.dat has NO $BROKER server. Labels found: ${labels:-none}"
    return 1
  fi
  return 0
}

adopt() { mt5_broker_adopt_install "$BROKER" 2>/dev/null || true; }

finish_ok() {
  say "Folder: $DEST_DIR"
  say "Log: $LOG_FILE"
  say "PASS: $BROKER MT5 installed with its own server list."
  say "OK: servers.dat has $BROKER servers:"
  mt5_broker_server_labels "$BROKER" | head -n 10 | sed 's/^/    /' | while IFS= read -r l; do say "    $l"; done
  say "Install $BROKER took $(elapsed)s"
  printf 'MT5 INSTALLED - %s - %s\n' "$BROKER" "$DEST_DIR" >> "$LOG_FILE"
  exit 0
}

# The last log line is always one plain sentence with the exact reason.
finish_fail() {
  local why="$1"
  err "FAILED BECAUSE $why"
  err "Log: $LOG_FILE"
  printf 'FAILED BECAUSE %s - log: %s\n' "$why" "$LOG_FILE" >> "$LOG_FILE"
  exit 1
}

# Every Studio-only fact the owner must paste back. No password is in here.
report_failure() {
  local code clen ctype
  read -r code clen ctype <<EOF
$(http_probe "$INSTALLER_URL")
EOF
  err "---- paste this back (no passwords are in these files) ----"
  err "broker: $BROKER"
  err "installer URL: $INSTALLER_URL"
  err "installer HTTP: ${code:-?}, expected $(bytes_mb "${clen:-0}") MB (${clen:-0} bytes), type ${ctype:-?}"
  err "installer file: $([ -f "$INSTALLER" ] && echo present || echo missing)"
  ls -lh "$INSTALLER" 2>/dev/null | sed 's/^/    /' >&2 || true
  err "installer type: $(file -b "$INSTALLER" 2>/dev/null || echo 'file(1) not installed')"
  err "installer first bytes: $(head -c 16 "$INSTALLER" 2>/dev/null | od -An -tx1 | tr -s ' ')"
  err "wine: $WINE_BIN ($("$WINE_BIN" --version 2>/dev/null || echo unknown))"
  err "wine exit code: $WINE_RC"
  err "prefix: $WINEPREFIX (size $(du -sh "$WINEPREFIX" 2>/dev/null | cut -f1)), whoami=$(whoami) uid=$(id -u)"
  ls -ld "$WINEPREFIX" 2>/dev/null | sed 's/^/    /' >&2 || true
  err "display: $DISPLAY_USE alive=$(x_display_alive "$DISPLAY_USE" && echo yes || echo no)"
  err "disk: $(df -h /tmp 2>/dev/null | awk 'NR==2 {print $4" free on "$6}')"
  err "Deriv CDN reachable: $(curl -sI -o /dev/null -w '%{http_code} in %{time_total}s' --max-time 20 https://download.mql5.com/ 2>/dev/null || echo unreachable)"
  err "folder: $DEST_DIR exists=$([ -d "$DEST_DIR" ] && echo yes || echo no) terminal64=$([ -f "$TERMINAL" ] && echo yes || echo no)"
  err "--- last 50 lines of $INSTALL_LOG"
  tail -n 50 "$INSTALL_LOG" 2>/dev/null | sed 's/^/    /' >&2 || true
  err "--- $DEST_DIR"
  ls -la "$DEST_DIR" 2>/dev/null | head -n 20 | sed 's/^/    /' >&2 || true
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

# ---- D. direct package fallback, after the .exe failed once --------------
install_from_package() {
  local ext pkg work src
  if [ -z "$PACKAGE_URL" ]; then
    say "No direct package link is published for $BROKER, so the fallback cannot run."
    return 1
  fi
  say "== Fallback: direct terminal package (the .exe is NOT retried) =="
  case "${PACKAGE_URL%%\?*}" in
    *.zip) ext="zip" ;;
    *.exe) ext="exe" ;;
    *) ext="bin" ;;
  esac
  pkg="$DOWNLOADS/${BROKER}_package.$ext"
  fetch_file "$PACKAGE_URL" "$pkg" "$([ "$ext" = "exe" ] && echo 1 || echo 0)" || return 1
  if [ "$ext" = "zip" ]; then
    if ! command -v unzip >/dev/null 2>&1; then
      err "ERROR: the package is a .zip but unzip is not installed."
      err "Fix: sudo apt-get install -y unzip"
      return 1
    fi
    work="$DOWNLOADS/${BROKER}_package.d"
    rm -rf "$work"
    mkdir -p "$work"
    if ! unzip -o -q "$pkg" -d "$work" 2>>"$LOG_FILE"; then
      err "ERROR: unzip failed on $pkg. Last error:"
      tail -n 5 "$LOG_FILE" | sed 's/^/    /' >&2 || true
      return 1
    fi
    src="$(find "$work" -name terminal64.exe -print 2>/dev/null | head -n 1)"
    if [ -z "$src" ]; then
      err "ERROR: the package has no terminal64.exe after unzip."
      ls -la "$work" 2>/dev/null | head -n 15 | sed 's/^/    /' >&2 || true
      return 1
    fi
    src="$(dirname "$src")"
    mkdir -p "$DEST_DIR"
    if ! cp -a "$src"/. "$DEST_DIR"/ 2>>"$LOG_FILE"; then
      err "ERROR: could not copy the package into $DEST_DIR."
      return 1
    fi
    say "Unpacked the package into $DEST_DIR"
  else
    INSTALLER="$pkg"
    run_installer_once
  fi
  adopt
  verify_install
}

# ---- main -----------------------------------------------------------------
say "== $BROKER MT5 install (one try, bounded, no delete) =="
say "Prefix: $WINEPREFIX"
say "Log: $LOG_FILE"

stop_old_mt5 || exit 1
disk_check || exit 1
prepare_wine_for_installer

# Nothing is deleted here: --force-reinstall only moves the old folder aside.
if [ "$FORCE_REINSTALL" = "1" ] && [ -e "$DEST_DIR" ]; then
  say "Moving the old $BROKER folder aside: $DEST_DIR -> $DEST_DIR.old-$(date +%Y%m%d%H%M%S)"
  mv "$DEST_DIR" "$DEST_DIR.old-$(date +%Y%m%d%H%M%S)" || {
    err "ERROR: could not move the old folder aside."
    finish_fail "could not move $DEST_DIR aside"; }
fi

# A generic install in the way makes the next install land on top of it.
park_generic_mt5 || true

say "Downloading the official $BROKER installer (limit ${DOWNLOAD_TIMEOUT}s)"
if [ -s "$INSTALLER" ] && head -c 2 "$INSTALLER" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
  say "OK: installer already downloaded: $INSTALLER ($(stat -c%s "$INSTALLER" 2>/dev/null || echo 0) bytes)"
else
  fetch_file "$INSTALLER_URL" "$INSTALLER" 1 || {
    report_failure
    finish_fail "the $BROKER installer download failed for $INSTALLER_URL"; }
fi

# Exactly one run of the vendor .exe. No second try, no loop.
run_installer_once
adopt
if verify_install; then finish_ok; fi

# A branded installer sometimes ignores /path: and writes MetaTrader 5.
adopt
if verify_install; then finish_ok; fi

if [ -s "$TERMINAL" ] && ! mt5_broker_has_servers "$BROKER"; then
  if seed_servers_dat; then
    adopt
    if verify_install; then finish_ok; fi
  fi
fi

say "The .exe installer did not give a usable $BROKER terminal. It is not retried."
if install_from_package; then finish_ok; fi

say "Nothing was deleted: folder $DEST_DIR, installer $INSTALLER and log $LOG_FILE are kept."
while IFS= read -r _generic; do
  [ -n "$_generic" ] || continue
  err "ERROR: the installer ignored /path: and installed generic MetaTrader 5, not $BROKER."
  err "Generic folder: $_generic"
done <<EOF
$(generic_mt5_dirs)
EOF
report_failure
finish_fail "the $BROKER terminal was not installed (wine exit code $WINE_RC, see the facts above)"

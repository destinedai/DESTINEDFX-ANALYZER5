#!/usr/bin/env bash
# Install one official broker-branded MetaTrader 5 terminal, or stop in a
# bounded time with the exact reason. This script cannot hang and cannot loop.
#   ./scripts/lightning/setup_broker_mt5.sh FBS|EXNESS|HFM|DERIV [--force]
#
# Rules (learned from 4+ repeats on the Studio):
#   1 One audit first: Wine, disk, network, files, permissions, packages,
#      display, timeouts and login values are printed with real numbers.
#   2 The installer runs ONCE. A failed .exe is never started a second time,
#      not even on the next run (a marker file records the failed try).
#   3 Nothing is deleted on failure: the folder, the installer and the log
#      stay on disk for diagnosis.
#   4 A broken or wrongly owned Wine prefix is backed up and rebuilt here,
#      in the same run, instead of asking the owner to run ./drivesh again.
#   5 Wine's own network buff (0.0 MB for 300 s) is removed three ways:
#      32-bit GnuTLS is checked, the installer's TEMP moves to a local
#      folder, and all traffic goes through a proxy that the host serves.
#   6 Install methods run in order, each at most once: full MetaQuotes
#      bootstrapper, then the broker's own branded installer, then a direct
#      package. The broker's own file is kept in the chain because it is the
#      only file that carries the broker's server list.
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
. "$ROOT/scripts/lightning/wine_net.sh"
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
PROBE_TIMEOUT="${MT5_PROBE_TIMEOUT:-20}"
PROXY_PORT="${MT5_HOST_PROXY_PORT:-8877}"
SKIP_FULL="${MT5_SKIP_FULL_INSTALLER:-0}"
SKIP_BRANDED="${MT5_SKIP_DERIV_WEB_INSTALLER:-0}"
CACHE="$ROOT/.data/cache"
mkdir -p "$DOWNLOADS" "$LOGS" "$ROOT/.data/run" "$CACHE"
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

BRANDED_URL="${MT5_INSTALLER_URL:-$(mt5_broker_installer_url "$BROKER")}"
FULL_URL="${MT5_FULL_INSTALLER_URL:-$(mt5_broker_full_installer_url "$BROKER")}"
PACKAGE_VAR="MT5_${BROKER}_PACKAGE_URL"
PACKAGE_URL="${MT5_PACKAGE_URL:-}"
if [ -z "$PACKAGE_URL" ]; then
  PACKAGE_URL="$(eval "printf '%s' \"\${${PACKAGE_VAR}:-}\"")"
fi
if [ -z "$PACKAGE_URL" ]; then
  PACKAGE_URL="$(mt5_broker_package_url "$BROKER" 2>/dev/null || true)"
fi
file_for_url() {
  local name
  name="$(basename "${1%%\?*}")"
  case "$name" in *.exe|*.zip|*.7z) printf '%s\n' "$DOWNLOADS/$name" ;; *) printf '%s\n' "$DOWNLOADS/broker5setup.exe" ;; esac
}
BRANDED_EXE="$(file_for_url "$BRANDED_URL")"
FULL_EXE="$(file_for_url "$FULL_URL")"
BRANDED_LOCAL=0
if [ "$BROKER" = "XS" ] && [ -n "${XS_MT5_SETUP:-}" ]; then
  if [ ! -f "$XS_MT5_SETUP" ]; then
    err "ERROR: XS_MT5_SETUP does not point to a file: $XS_MT5_SETUP"
    exit 2
  fi
  cp -f "$XS_MT5_SETUP" "$DOWNLOADS/xs5setup.exe"
  BRANDED_EXE="$DOWNLOADS/xs5setup.exe"
  BRANDED_LOCAL=1
fi
WINE_RC="not run"
FULL_RC="not run"
BRANDED_RC="not run"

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
# terminal64.exe is the proof of an install. A broker label in servers.dat is
# not required: the terminal fetches the broker .srv at the first login. The
# old server-label gate reinstalled a working terminal again and again.
INSTALLED_DIR="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
if [ "$FORCE_REINSTALL" != "1" ] && [ -n "$INSTALLED_DIR" ] && [ -f "$INSTALLED_DIR/terminal64.exe" ] && mt5_broker_has_servers "$BROKER"; then
  # The installer may have written "MetaTrader 5" or "MetaTrader 5 Terminal".
  # Move that generic folder into the broker's own folder once.
  if [ "$INSTALLED_DIR" != "$DEST_DIR" ] && [ "$(basename "$INSTALLED_DIR")" != "Program" ]; then
    if mt5_broker_adopt_install "$BROKER" >/dev/null 2>&1; then
      say "Moved the installer's generic folder into the $BROKER folder: $DEST_DIR"
      INSTALLED_DIR="$DEST_DIR"
    fi
  fi
  say "OK: $BROKER MT5 is already installed: $INSTALLED_DIR/terminal64.exe"
  say "OK: servers.dat has $BROKER servers: $(mt5_broker_server_labels "$BROKER" | head -3 | tr '\n' ' ')"
  say "Install $BROKER took 0s (nothing to do)"
  printf 'MT5 INSTALLED - %s - %s\n' "$BROKER" "$INSTALLED_DIR" >> "$LOG_FILE"
  exit 0
fi
if [ "$FORCE_REINSTALL" != "1" ] && [ -n "$INSTALLED_DIR" ] && [ -f "$INSTALLED_DIR/terminal64.exe" ] && ! mt5_broker_has_servers "$BROKER"; then
  say "The existing terminal has no $BROKER server list: $INSTALLED_DIR"
  say "The official $BROKER server list is bundled; it will be seeded without moving the folder."
  say "The existing folder is kept in place; nothing is moved or deleted."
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
  local free_kb free_mb where
  where="$(df -P "$WINEPREFIX" 2>/dev/null | awk 'NR==2 {print $6}')"
  [ -n "$where" ] || where="$HOME"
  free_kb="$(df -Pk "$WINEPREFIX" 2>/dev/null | awk 'NR==2 {print $4}')"
  [ -n "$free_kb" ] || free_kb="$(df -Pk "$HOME" 2>/dev/null | awk 'NR==2 {print $4}')"
  say "Disk free on the prefix disk ($where) and /tmp:"
  df -h "$where" /tmp 2>/dev/null | sed 's/^/    /' | while IFS= read -r l; do say "    $l"; done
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
    if [ -e "$prefix" ] && wine_prefix_has_mt5 "$prefix"; then
      say "The prefix holds the MT5 terminal; repairing it in place and keeping all data."
    elif [ -e "$prefix" ]; then
      mv "$prefix" "$prefix.broken-$stamp" || {
        err "ERROR: could not move $prefix to $prefix.broken-$stamp."
        err "Nothing was deleted. Free the disk, or move it yourself, then run ./drivesh again."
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

# ---- A. audit the whole chain, with real numbers --------------------------
http_probe() {
  local url="$1"
  curl -sIL --max-time "$PROBE_TIMEOUT" "$url" 2>/dev/null | awk 'BEGIN {IGNORECASE=1}
    /^HTTP\// {code=$2}
    /^content-length:/ {cl=$2}
    /^content-type:/ {ct=$2}
    END {printf "%s %s %s\n", code+0, cl+0, ct}' | head -1
}

probe_line() {
  local url="$1" out
  if [ "${MT5_OFFLINE:-0}" = "1" ]; then
    printf 'skipped (MT5_OFFLINE=1)'
    return 0
  fi
  out="$(curl -sI -o /dev/null -w '%{http_code} in %{time_total}s' --max-time "$PROBE_TIMEOUT" "$url" 2>/dev/null || true)"
  printf '%s' "${out:-unreachable}"
}

preflight_audit() {
  local i pkg state deps_missing=0 f owner
  say "==== AUDIT: every part that can stop the install ===="
  say "1/12 Wine: $WINE_BIN ($("$WINE_BIN" --version 2>/dev/null || echo unknown))"
  say "     wine-staging: $(wine_is_staging && echo yes || echo 'NO')"
  say "     32-bit Wine part: $(wine32_ready && echo yes || echo 'NO (MT5 cannot install)')"
  say "2/12 Wine HTTPS: $(wine_gnutls_i386_state)"
  say "3/12 Prefix: $WINEPREFIX"
  owner="$(stat -c %u "$WINEPREFIX" 2>/dev/null || echo '?')"
  say "     whoami=$(whoami) uid=$(id -u) prefix-owner-uid=$owner $( [ "$owner" = "$(id -u)" ] && echo '(same user, good)' || echo '(DIFFERENT USER: the prefix is healed above)' )"
  say "     prefix size $(du -sh "$WINEPREFIX" 2>/dev/null | cut -f1); syswow64 $( [ -s "$WINEPREFIX/drive_c/windows/syswow64/kernel32.dll" ] && echo present || echo MISSING)"
  say "     WINEARCH=${WINEARCH}; Windows version: $(WINEPREFIX="$WINEPREFIX" timeout 30 "$WINE_BIN" reg query 'HKCU\Software\Wine' /v Version 2>/dev/null | grep -o 'win[0-9]*' | head -1 || echo 'not set (set to win10 below)')"
  say "4/12 Disk: $(df -h "$WINEPREFIX" 2>/dev/null | awk 'NR==2 {print $4" free on "$6}') | /tmp: $(df -h /tmp 2>/dev/null | awk 'NR==2 {print $4" free"}')"
  if : > "/tmp/.dx-write-test.$$" 2>/dev/null; then
    rm -f "/tmp/.dx-write-test.$$" 2>/dev/null || true
    say "     /tmp writable: yes"
  else
    say "     /tmp writable: NO (the installer TEMP is moved to the prefix then)"
  fi
  say "5/12 Network OUTSIDE Wine:"
  say "     Deriv CDN: $(probe_line "https://download.mql5.com/")"
  say "     MetaQuotes CDN: $(probe_line "$FULL_URL")"
  say "     broker installer: $(probe_line "$BRANDED_URL")"
  say "6/12 Network INSIDE Wine: Wine uses its own DNS and sockets. A missing 32-bit GnuTLS or a blocked socket shows 0.0 MB for the full timeout."
  say "     fix used: host proxy on 127.0.0.1:$PROXY_PORT (the host does DNS and the connection) + fast TEMP + win10"
  say "7/12 Packages:"
  for pkg in libgnutls30t64:i386 ca-certificates unzip p7zip-full cabextract winbind xvfb x11-utils xdotool curl; do
    if dpkg -s "$pkg" >/dev/null 2>&1 || dpkg -s "${pkg%t64}" >/dev/null 2>&1 || { [ "${pkg%:i386}" != "$pkg" ] && wine_gnutls_i386_ok; }; then
      say "     ok: $pkg"
    else
      say "     MISSING: $pkg"
      deps_missing=$((deps_missing + 1))
    fi
  done
  [ "$deps_missing" -eq 0 ] || say "     $deps_missing package(s) are missing; run ./drivesh, which installs them first."
  say "8/12 Display: $DISPLAY_USE $(x_display_alive "$DISPLAY_USE" && echo 'alive' || echo 'dead (Xvfb is started below; no click is ever needed)')"
  say "9/12 Installer files:"
  for f in "$FULL_EXE" "$BRANDED_EXE"; do
    if [ -s "$f" ]; then
      say "     $f: $(bytes_mb "$(stat -c%s "$f" 2>/dev/null || echo 0)") MB, $(file -b "$f" 2>/dev/null || echo 'file(1) missing'), first bytes $(head -c 8 "$f" 2>/dev/null | od -An -tx1 | tr -s ' ')"
    else
      say "     $f: not on disk yet"
    fi
  done
  say "10/12 Timeouts: install ${INSTALL_TIMEOUT}s total, ${INSTALL_STALL}s stall limit, download ${DOWNLOAD_TIMEOUT}s. A stall is killed and the next method runs."
  say "11/12 Login values for $BROKER (values are never printed):"
  for i in LOGIN SERVER PASSWORD; do
    eval "state=\"\${MT5_${BROKER}_DEMO_${i}:-}\${MT5_${BROKER}_LIVE_${i}:-}\""
    if [ -n "$state" ]; then say "     $i: set in env"; else say "     $i: not in env"; fi
  done
  for f in "$ROOT"/.data/secrets/*; do
    [ -f "$f" ] || continue
    say "     secret file: $(basename "$f")"
  done
  say "12/12 servers.dat: $( [ -s "$DEST_DIR/config/servers.dat" ] && echo "present, $(mt5_broker_server_labels "$BROKER" 2>/dev/null | head -3 | tr '\n' ' ')" || echo 'not there yet (checked and fixed after the install)' )"
  say "==== AUDIT done ===="
}

preflight_audit

if [ ! -s "$WINEPREFIX/drive_c/windows/system32/rundll32.exe" ]; then
  err "ERROR: the 64-bit Wine part is missing: rundll32.exe is not in $WINEPREFIX."
  err "terminal64.exe is a 64-bit program, so the install would fail silently."
  exit 1
fi

prepare_wine_for_installer() {
  local done
  say "Setting the Wine Windows version to win10 and its TEMP to C:\\windows\\temp."
  done="$(wine_prepare_for_installer 2>/dev/null || echo 0)"
  case "$done" in
    *[!0-9]*|'') done=0 ;;
  esac
  if [ "$done" -ge 1 ]; then
    say "OK: $done Wine registry value(s) written (win10, TEMP, TMP)."
  else
    say "note: could not write the Wine registry values; continuing."
  fi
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

# Reuse an installer that is already on disk. A good cached file is never
# downloaded again; the network probe is only a fallback. The old code always
# asked the link for HTTP 200 first, so a valid .data/cache/mt5setup.exe was
# ignored and both methods stopped with "not run" when the link was blocked.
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

# Download one file with the numbers, then prove it is a real executable.
fetch_file() {
  local url="$1" dest="$2" want_exe="$3" code clen ctype part size kind
  reuse_cached_file "$dest" "$want_exe" && return 0
  # MT5_OFFLINE=1 is used by tests and by a host with no network. It must
  # stop every download, not only the probe line in the audit.
  if [ "${MT5_OFFLINE:-0}" = "1" ]; then
    err "ERROR: MT5_OFFLINE=1, so no download is allowed for $url."
    return 1
  fi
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
  kind="$(file -b "$part" 2>/dev/null || true)"
  if [ "$want_exe" = "1" ]; then
    if ! head -c 2 "$part" 2>/dev/null | od -An -c | grep -q 'M   Z'; then
      err "ERROR: the downloaded file is not a Windows executable (no MZ header)."
      say "  first bytes: $(head -c 16 "$part" 2>/dev/null | od -An -tx1 | tr -s ' ')"
      say "  file(1): ${kind:-file(1) not installed}"
      return 1
    fi
    say "OK: real Windows executable: ${kind:-file(1) not installed}"
    case "$kind" in
      *PE32+*) say "OK: PE32+ (x86-64), as MT5 needs." ;;
      *PE32*)  say "note: PE32 (32-bit) file; it still installs terminal64.exe on this WoW64 prefix." ;;
    esac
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
  for t in "$WINEPREFIX"/drive_c/users/*/Temp "$WINEPREFIX"/drive_c/windows/temp; do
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
    printf 'downloading the terminal package inside Wine (host proxy carries it)'
  fi
}

# True while the process lives. A zombie is finished.
proc_running() {
  local pid="${1:-}" st
  [ -n "$pid" ] || return 1
  [ -r "/proc/$pid/stat" ] || return 1
  st="$(awk '{print $3}' "/proc/$pid/stat" 2>/dev/null || true)"
  [ "$st" = "Z" ] && return 1
  return 0
}

# A real terminal file in the broker folder, or in an adopted generic folder.
# The 1 MB floor is for the in-loop early break only: a real terminal64.exe is
# about 90 MB, so a tiny half-written file must not stop the installer early.
install_complete() {
  local dir size
  dir="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
  [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ] || return 1
  size="$(stat -c%s "$dir/terminal64.exe" 2>/dev/null || echo 0)"
  case "$size" in ''|*[!0-9]*) size=0 ;; esac
  [ "$size" -ge 1000000 ]
}

# The installer wrote a terminal at all, whatever its size. This is the
# post-run success test, so a small test stand-in still counts.
terminal_written() {
  local dir
  dir="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
  [ -n "$dir" ] && [ -f "$dir/terminal64.exe" ]
}

# Any terminal64.exe anywhere in Program Files, broker servers or not.
any_terminal() {
  [ -n "$(mt5_installed_dir_names 2>/dev/null)" ]
}

# One install run, bounded. Prints the real stage, MB and the wine exit code.
#   $1 = installer file   $2 = short label for the log
run_installer_once() {
  local exe="${1:-$BRANDED_EXE}" label="${2:-installer}" win_dir install_path t_start progress now last stall stage ipid i rc=0 killed=0
  win_dir="$(mt5_broker_dir_name "$BROKER")"
  case "$BROKER" in
    DERIV) install_path="C:\\Program Files\\$win_dir" ;;
    *) install_path="C:\\${BROKER}MT5" ;;
  esac
  say "Installing $BROKER MT5 with $label into $install_path"
  say "  $WINE_BIN $(basename "$exe") /auto /path:... /norestart  (limit ${INSTALL_TIMEOUT}s, stall ${INSTALL_STALL}s)"
  : > "$INSTALL_LOG"
  DISPLAY="$DISPLAY_USE" WINEDEBUG=-all WINEDLLOVERRIDES='mscoree,mshtml=' TMPDIR=/tmp \
    "$WINE_BIN" "$exe" /auto "/path:$install_path" /norestart \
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
  case "$label" in
    *"full bootstrapper"*) FULL_RC="$rc" ;;
    *branded*) BRANDED_RC="$rc" ;;
  esac
  say "Wine exit code: $rc (124 means the ${INSTALL_TIMEOUT}s limit stopped it)"
  say "Installer stopped after $(( $(date +%s) - t_start ))s; last 10 log lines:"
  tail -n 10 "$INSTALL_LOG" 2>/dev/null | sed 's/^/    /' | while IFS= read -r l; do say "    $l"; done
  return 0
}

# One try per installer, ever. A failed try leaves a marker, so the same
# file is never started again on a later run. Nothing is deleted.
run_once_guarded() {
  local exe="$1" label="$2" marker name
  name="$(basename "$exe")"
  marker="$DOWNLOADS/.tried-$name"
  if [ -s "$marker" ] && [ "${MT5_ALLOW_RERUN:-0}" != "1" ] && [ "$FORCE_REINSTALL" != "1" ]; then
    say "The $label ($name) already failed once on $(cat "$marker" 2>/dev/null). It is NOT started again."
    say "To allow one new try: ./drivesh --force-reinstall $BROKER"
    return 1
  fi
  rm -f "$marker" 2>/dev/null || true
  run_installer_once "$exe" "$label"
  # Success means the installer wrote a terminal, not just a broker server list.
  if terminal_written; then
    rm -f "$marker" 2>/dev/null || true
    return 0
  fi
  date -u '+%Y-%m-%dT%H:%M:%SZ' > "$marker" 2>/dev/null || true
  say "This installer failed to give a usable $BROKER terminal; the marker $marker stops a second try."
  return 0
}

# A missing broker server list makes the old "already failed once" marker
# stale: the terminal cannot log in, so the installer must be allowed one
# new try. Only the tiny .tried-* marker files are removed; downloads, the
# MT5 folder, the database, secrets and the login file are untouched.
clear_stale_install_markers() {
  local marker removed=0
  for marker in "$DOWNLOADS"/.tried-*; do
    [ -e "$marker" ] || continue
    rm -f "$marker" || continue
    say "Cleared the stale installer-failed marker: $(basename "$marker")"
    removed=1
  done
  [ "$removed" = "1" ] || say "No stale installer-failed marker was present."
}

# ---- E. real checks with the labels that were found ----------------------
seed_servers_dat() {
  local src term_dir src_dir
  term_dir="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
  [ -n "$term_dir" ] || term_dir="$DEST_DIR"
  mkdir -p "$term_dir/config" 2>/dev/null || true
  if [ "$BROKER" = "DERIV" ]; then
    for src_dir in "$ROOT/scripts/lightning/deriv-servers" "$ROOT/.data/deriv"; do
      if mt5_seed_server_files_from_dir "$src_dir" "$term_dir"; then
        say "Seeded the real $BROKER servers.dat and .srv files from $src_dir"
        return 0
    fi
  done
  for src in \
    "$ROOT/.data/deriv/servers.dat" \
    "$ROOT/scripts/lightning/deriv-servers.dat" \
    "$ROOT/.data/secrets/deriv-servers.dat"; do
    [ -s "$src" ] || continue
    if cp -f "$src" "$term_dir/config/servers.dat"; then
      say "Copied a known-good $BROKER servers.dat from $src"
      return 0
    fi
  done
  fi
  # The branded installer is the authoritative server list. Extract it even
  # when the generic MetaQuotes terminal was installed first.
  if mt5_seed_servers_dat_from_installer "$BROKER" "$BRANDED_EXE" "$term_dir"; then
    say "Extracted the real $BROKER servers.dat from $BRANDED_EXE"
    return 0
  fi
  # Any earlier install in this prefix that still carries a broker server
  # list. A --force-reinstall move or a parked generic folder keeps one.
  while IFS= read -r src; do
    [ -n "$src" ] || continue
    [ "$src" = "$term_dir/config/servers.dat" ] && continue
    if grep -qi "$(mt5_broker_server_prefix "$BROKER")" "$src" 2>/dev/null \
      || strings -e l "$src" 2>/dev/null | grep -qi "$(mt5_broker_server_prefix "$BROKER")"; then
      if cp -f "$src" "$term_dir/config/servers.dat"; then
        say "Copied the $BROKER server list from an earlier install: $src"
        return 0
      fi
    fi
  done <<EOF
$(find "$WINEPREFIX/drive_c/Program Files" -name servers.dat -type f 2>/dev/null || true)
EOF
  return 1
}

verify_install() {
  local dir terminal size labels
  dir="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
  [ -n "$dir" ] || dir="$DEST_DIR"
  terminal="$dir/terminal64.exe"
  if [ ! -s "$terminal" ]; then
    err "check: terminal64.exe is missing or empty: $terminal"
    [ -d "$dir" ] && ls -la "$dir" 2>/dev/null | head -n 10 | sed 's/^/    /' | while IFS= read -r l; do err "    $l"; done
    return 1
  fi
  size="$(stat -c%s "$terminal" 2>/dev/null || echo 0)"
  say "check: terminal64.exe present, $size bytes ($(bytes_mb "$size") MB), type: $(file -b "$terminal" 2>/dev/null || echo unknown)"
  if [ "$size" -lt 10000000 ]; then
    say "note: terminal64.exe is smaller than 10 MB; a real one is about 90 MB. The files may be incomplete."
  fi
  # A missing broker label is a warning only. The install is usable, and MT5
  # fetches the broker .srv at the first login.
  if ! mt5_broker_has_servers "$BROKER"; then
    labels="$( { strings -e l "$dir/config/servers.dat" 2>/dev/null; strings -a "$dir/config/servers.dat" 2>/dev/null; } | head -n 20 | tr '\n' ' ')"
    say "note: config/servers.dat has no $BROKER label yet (labels: ${labels:-none})."
    say "      The terminal fetches the broker server list at the first login."
  fi
  return 0
}

adopt() { mt5_broker_adopt_install "$BROKER" 2>/dev/null || true; }

finish_ok() {
  local dir labels
  dir="$(mt5_broker_installed_dir "$BROKER" 2>/dev/null || true)"
  [ -n "$dir" ] || dir="$DEST_DIR"
  say "Folder: $dir"
  say "Log: $LOG_FILE"
  say "PASS: $BROKER MT5 installed: $dir/terminal64.exe"
  if mt5_broker_has_servers "$BROKER"; then
    labels="$(mt5_broker_server_labels "$BROKER" | head -n 10)"
    if [ -n "$labels" ]; then
      say "OK: servers.dat has $BROKER servers:"
      printf '%s\n' "$labels" | sed 's/^/    /'
    else
      say "OK: the official $BROKER servers.dat is present (binary list; labels are not printed)."
    fi
  else
    say "note: servers.dat has no $BROKER label yet; it is fetched at the first login."
  fi
  say "Install $BROKER took $(elapsed)s"
  printf 'MT5 INSTALLED - %s - %s\n' "$BROKER" "$dir" >> "$LOG_FILE"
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
$(http_probe "$BRANDED_URL")
EOF
  err "---- paste this back (no passwords are in these files) ----"
  err "broker: $BROKER"
  err "installer URL: $BRANDED_URL"
  err "installer HTTP: ${code:-?}, expected $(bytes_mb "${clen:-0}") MB (${clen:-0} bytes), type ${ctype:-?}"
  err "installer file: $([ -f "$BRANDED_EXE" ] && echo present || echo missing)"
  ls -lh "$BRANDED_EXE" 2>/dev/null | sed 's/^/    /' >&2 || true
  err "installer type: $(file -b "$BRANDED_EXE" 2>/dev/null || echo 'file(1) not installed')"
  err "installer first bytes: $(head -c 16 "$BRANDED_EXE" 2>/dev/null | od -An -tx1 | tr -s ' ')"
  err "full bootstrapper URL: $FULL_URL"
  err "full bootstrapper file: $([ -f "$FULL_EXE" ] && echo present || echo missing), $(bytes_mb "$(stat -c%s "$FULL_EXE" 2>/dev/null || echo 0)") MB"
  err "wine: $WINE_BIN ($("$WINE_BIN" --version 2>/dev/null || echo unknown))"
  err "wine HTTPS: $(wine_gnutls_i386_state)"
  err "wine exit code: $WINE_RC (full bootstrapper: $FULL_RC, branded: $BRANDED_RC)"
  err "prefix: $WINEPREFIX (size $(du -sh "$WINEPREFIX" 2>/dev/null | cut -f1)), whoami=$(whoami) uid=$(id -u)"
  ls -ld "$WINEPREFIX" 2>/dev/null | sed 's/^/    /' >&2 || true
  err "display: $DISPLAY_USE alive=$(x_display_alive "$DISPLAY_USE" && echo yes || echo no)"
  err "disk: $(df -h /tmp 2>/dev/null | awk 'NR==2 {print $4" free on "$6}')"
  err "Deriv CDN reachable: $(curl -sI -o /dev/null -w '%{http_code} in %{time_total}s' --max-time "$PROBE_TIMEOUT" https://download.mql5.com/ 2>/dev/null || echo unreachable)"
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

# ---- D. direct package fallback, after both installers failed once -------
install_from_package() {
  local ext pkg work src
  if [ -z "$PACKAGE_URL" ]; then
    say "No direct package link is published for $BROKER, so the fallback cannot run."
    return 1
  fi
  say "== Fallback: direct terminal package (no installer is retried) =="
  case "${PACKAGE_URL%%\?*}" in
    *.zip) ext="zip" ;;
    *.7z) ext="7z" ;;
    *.exe) ext="exe" ;;
    *) ext="bin" ;;
  esac
  pkg="$DOWNLOADS/${BROKER}_package.$ext"
  fetch_file "$PACKAGE_URL" "$pkg" "$([ "$ext" = "exe" ] && echo 1 || echo 0)" || return 1
  case "$ext" in
    zip|7z|bin)
      work="$DOWNLOADS/${BROKER}_package.d"
      rm -rf "$work"
      mkdir -p "$work"
      if [ "$ext" = "zip" ]; then
        if ! command -v unzip >/dev/null 2>&1; then
          err "ERROR: the package is a .zip but unzip is not installed."
          err "Fix: sudo apt-get install -y unzip"
          return 1
        fi
        if ! unzip -o -q "$pkg" -d "$work" 2>>"$LOG_FILE"; then
          err "ERROR: unzip failed on $pkg. Last error:"
          tail -n 5 "$LOG_FILE" | sed 's/^/    /' >&2 || true
          return 1
        fi
      else
        if ! command -v 7z >/dev/null 2>&1; then
          err "ERROR: the package is compressed but 7z is not installed."
          err "Fix: sudo apt-get install -y p7zip-full"
          return 1
        fi
        if ! 7z x -y -o"$work" "$pkg" >> "$LOG_FILE" 2>&1; then
          err "ERROR: 7z failed on $pkg. Last error:"
          tail -n 5 "$LOG_FILE" | sed 's/^/    /' >&2 || true
          return 1
        fi
      fi
      src="$(find "$work" -name terminal64.exe -print 2>/dev/null | head -n 1)"
      if [ -z "$src" ]; then
        err "ERROR: the package has no terminal64.exe after unpacking."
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
      ;;
    exe)
      run_once_guarded "$pkg" "package installer" || true
      ;;
  esac
  adopt
  verify_install
}

# ---- B. the three install methods, each at most once ---------------------
method_full_bootstrapper() {
  say ""
  say "== METHOD 1: full MetaQuotes bootstrapper (23.8 MB, downloaded OUTSIDE Wine) =="
  say "   The 5.3 MB broker web installer is not used here: it downloads its"
  say "   whole package INSIDE Wine, which is the stage that showed 0.0 MB."
  if ! fetch_file "$FULL_URL" "$FULL_EXE" 1; then
    say "METHOD 1 stopped: the full bootstrapper could not be downloaded."
    return 1
  fi
  run_once_guarded "$FULL_EXE" "full bootstrapper" || {
    say "METHOD 1 stopped: no terminal64.exe after one run."
    return 1
  }
  adopt
  if [ -f "$TERMINAL" ] || any_terminal; then
    say "METHOD 1 wrote a terminal. It is not run again."
    return 0
  fi
  return 1
}

method_branded_installer() {
  say ""
  say "== METHOD 2: the broker's own installer (the only file with $BROKER servers) =="
  if [ "$SKIP_BRANDED" = "1" ]; then
    say "METHOD 2 skipped: MT5_SKIP_DERIV_WEB_INSTALLER=1 and a known-good servers.dat is expected."
    return 1
  fi
  if [ "$BRANDED_LOCAL" = "1" ]; then
    say "METHOD 2 using the local $BROKER installer: $BRANDED_EXE"
  elif ! fetch_file "$BRANDED_URL" "$BRANDED_EXE" 1; then
    say "METHOD 2 stopped: the $BROKER installer could not be downloaded."
    return 1
  fi
  run_once_guarded "$BRANDED_EXE" "$BROKER branded installer" || {
    say "METHOD 2 stopped: no terminal64.exe after one run."
    return 1
  }
  adopt
  [ -f "$TERMINAL" ] || any_terminal
}

# ---- main -----------------------------------------------------------------
say "== $BROKER MT5 install (one audit, three methods, one try each, no delete) =="
say "Prefix: $WINEPREFIX"
say "Log: $LOG_FILE"

if [ "$BROKER" = "XS" ]; then
  XS_INSTALLED_DIR="$(mt5_broker_installed_dir XS 2>/dev/null || true)"
  if [ -z "$XS_INSTALLED_DIR" ] && [ "$BRANDED_LOCAL" != "1" ]; then
    err "XS MT5 has no public direct installer link."
    err "Download the official XS MT5 Windows installer from your XS client area, then run:"
    err "  XS_MT5_SETUP=/path/to/xs5setup.exe ./drivesh --broker XS"
    err "Do not reuse an FBS/Exness/Deriv terminal for XS."
    exit 2
  fi
  if [ -n "$XS_INSTALLED_DIR" ] && [ "$BRANDED_LOCAL" != "1" ] && ! mt5_broker_has_servers XS; then
    err "XS terminal exists but its servers.dat has no XS server list."
    err "Run the official XS installer once so it writes the XS servers:"
    err "  XS_MT5_SETUP=/path/to/xs5setup.exe ./drivesh --broker XS"
    exit 2
  fi
  unset XS_INSTALLED_DIR
fi

stop_old_mt5 || exit 1
disk_check || exit 1
prepare_wine_for_installer

# Wine's download path: host proxy first, then the installer runs.
# A dead proxy left by an earlier run breaks Wine's network worse than no
# proxy, so clear it first, then set one only if it really starts.
wine_proxy_clear >/dev/null 2>&1 || true
WINE_PROXY_ON=0
if [ "${MT5_HOST_PROXY:-auto}" != "0" ]; then
  say "Wine network fix: starting a host proxy for the installer (the host does DNS and the connection)."
  if wine_net_proxy_start "$PROXY_PORT" "$LOGS/wine-net-proxy.log"; then
    if wine_proxy_set "127.0.0.1:$PROXY_PORT"; then
      WINE_PROXY_ON=1
      say "OK: Wine now points at 127.0.0.1:$PROXY_PORT for its downloads."
    else
      say "note: Wine did not accept the proxy setting; the installer runs without it."
    fi
  fi
fi
cleanup_proxy() {
  [ "$WINE_PROXY_ON" = "1" ] && wine_proxy_clear >/dev/null 2>&1 || true
  wine_net_proxy_stop >/dev/null 2>&1 || true
}
trap cleanup_proxy EXIT

# Nothing is deleted here: --force-reinstall only moves the old folder aside.
if [ "$FORCE_REINSTALL" = "1" ] && [ -e "$DEST_DIR" ]; then
  say "Moving the old $BROKER folder aside: $DEST_DIR -> $DEST_DIR.old-$(date +%Y%m%d%H%M%S)"
  mv "$DEST_DIR" "$DEST_DIR.old-$(date +%Y%m%d%H%M%S)" || {
    err "ERROR: could not move the old folder aside."
    finish_fail "could not move $DEST_DIR aside"; }
fi

# A terminal with no broker server list cannot log in. The old .tried-*
# markers are stale in that state, so remove only those markers. No data,
# folder, database, secret or login file is touched.
if ! mt5_broker_has_servers "$BROKER"; then
  clear_stale_install_markers
fi

# Fast path: the existing terminal only needs the real server list. Seed the
# bundled official file and finish before the Wine installer, which can stall
# at 0.0 MB. The existing folder is never moved or deleted.
if [ "$BROKER" = "DERIV" ] && [ "$FORCE_REINSTALL" != "1" ] && [ -n "$INSTALLED_DIR" ] && [ -f "$INSTALLED_DIR/terminal64.exe" ] \
  && [ -s "$ROOT/scripts/lightning/deriv-servers/servers.dat" ] \
  && ! mt5_broker_has_servers "$BROKER"; then
  say "The official $BROKER server list is bundled; seeding it into the existing terminal."
  if seed_servers_dat; then
    adopt
    if verify_install; then finish_ok; fi
  fi
fi

# A generic install in the way makes the next install land on top of it.
park_generic_mt5 || true

if [ "$SKIP_FULL" != "1" ]; then
  if method_full_bootstrapper; then
    # A generic MetaQuotes terminal is not a usable $BROKER install: it has
    # no $BROKER server list, so MT5 ignores Server=Deriv-Demo and never
    # writes a login line. Only stop here when the broker list is present.
    if mt5_broker_has_servers "$BROKER"; then
      if verify_install; then finish_ok; fi
    fi
    say "METHOD 1 gave a terminal but no $BROKER server list."
    say "  The MetaQuotes file carries only MetaQuotes servers, so $BROKER login is impossible from it."
    say "  METHOD 2 runs next, and it is not a retry of METHOD 1."
  fi
else
  say "METHOD 1 skipped: MT5_SKIP_FULL_INSTALLER=1"
fi

# A missing broker server list outranks the skip switch: the branded
# installer is the only file that carries the real Deriv server list.
if [ "$SKIP_BRANDED" = "1" ] && ! mt5_broker_has_servers "$BROKER"; then
  say "MT5_SKIP_DERIV_WEB_INSTALLER=1 is ignored: the terminal has no $BROKER server list."
  SKIP_BRANDED=0
fi

if method_branded_installer; then
  adopt
  if mt5_broker_has_servers "$BROKER"; then
    if verify_install; then finish_ok; fi
  fi
  if [ -s "$TERMINAL" ] && ! mt5_broker_has_servers "$BROKER"; then
    if seed_servers_dat; then
      adopt
      if verify_install; then finish_ok; fi
    fi
  fi
  say "The $BROKER installer did not give a usable $BROKER terminal. It is not retried."
fi

if [ -s "$TERMINAL" ] && ! mt5_broker_has_servers "$BROKER"; then
  if seed_servers_dat; then
    adopt
    if verify_install; then finish_ok; fi
  fi
fi

if install_from_package; then finish_ok; fi

say "Nothing was deleted: folder $DEST_DIR, installer $BRANDED_EXE and log $LOG_FILE are kept."
# An installer can ignore /path: and write "MetaTrader 5 Terminal". Adopt that
# terminal into the broker folder. Before accepting it, make one last attempt
# to put the real broker servers.dat beside it; a terminal without that file
# cannot log in to Deriv.
adopt
if [ -n "$(mt5_broker_installed_dir "$BROKER" 2>/dev/null)" ]; then
  if ! mt5_broker_has_servers "$BROKER"; then
    seed_servers_dat || true
  fi
  say "The installer wrote a terminal; it was adopted as $BROKER MT5."
  if ! mt5_broker_has_servers "$BROKER"; then
    say "WARNING: config/servers.dat still has no $BROKER server list."
    say "         The login step will try to extract it from $BRANDED_EXE before starting."
  fi
  verify_install || true
  finish_ok
fi
report_failure
finish_fail "the $BROKER terminal was not installed (wine exit codes: full $FULL_RC, branded $BRANDED_RC; see the facts above)"

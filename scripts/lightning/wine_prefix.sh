#!/usr/bin/env bash
# Shared Wine prefix checks. Source this file only; never run it alone.
#
# Why this exists (real Studio failure, root cause proven):
#   wine32 was missing because the i386 architecture was added AFTER the
#   apt install. The prefix then had no syswow64/kernel32.dll, wineboot
#   itself failed with "could not load kernel32.dll" (status c0000135),
#   and MT5 started as a ghost process with no window while /health still
#   claimed the prefix was configured. These helpers make that state
#   detectable, repairable and visible instead of silent.

# --- Wine-Staging marker and detection (proven ghost fix) -----------------
WINE_STAGING_MARKER_NAME="${WINE_STAGING_MARKER_NAME:-.wine-staging}"

wine_staging_candidates() {
  local cand
  for cand in /opt/wine-staging/bin /opt/wine-staging /opt/wine-stable/bin /opt/wine-stable; do
    if [ -x "$cand/wine" ]; then
      printf '%s %s %s %s\n' "$cand/wine" "$cand/wineboot" "$cand/winecfg" "$cand/wineboot"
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
    printf '%s %s %s %s\n' "$w" "$boot" "$d/winecfg" "$boot"
    return 0
  fi
  return 1
}

# The binary that must launch MT5. Prefer WineHQ Staging even when the
# caller's PATH still points at Ubuntu wine: mixing them rebuilt the prefix
# with one Wine and launched MT5 with the other, which is the proven ghost
# window. Prints one path, or "wine" when no candidate exists.
wine_launch_bin() {
  local w=""
  if [ -n "${WINE_BIN:-}" ] && [ -x "$WINE_BIN" ]; then printf '%s\n' "$WINE_BIN"; return 0; fi
  w="$(wine_staging_candidates 2>/dev/null | awk '{print $1}') "
  w="${w% }"
  if [ -n "$w" ] && [ -x "$w" ]; then printf '%s\n' "$w"; return 0; fi
  printf 'wine\n'
}

# Put the launch binary's folder first in PATH and export WINE_BIN, so every
# child process (Bridge, login script, installer) uses the same Wine.
wine_launch_path_fix() {
  local bin
  bin="$(wine_launch_bin)"
  case "$bin" in
    */*)
      [ -x "$bin" ] || return 0
      export WINE_BIN="$bin"
      export PATH="$(dirname "$bin"):$PATH"
      ;;
  esac
}

# The Wine that must install and launch MT5. Prints nothing when only a
# plain Ubuntu wine exists: mixing the two rebuilds the prefix under one Wine
# and launches under the other, which is the proven ghost window and install
# hang. Used by the installer, the login script and the terminal start.
wine_owned_bin() {
  local bin
  bin="$(wine_launch_bin)"
  case "$bin" in
    /opt/wine-staging/*) printf '%s\n' "$bin"; return 0 ;;
  esac
  if wine_is_staging; then printf '%s\n' "$bin"; return 0; fi
  return 1
}

# True when a program answers on this X display.
x_display_alive() {
  local display="${1:-${DISPLAY:-:1}}"
  command -v xdpyinfo >/dev/null 2>&1 || return 1
  xdpyinfo -display "$display" >/dev/null 2>&1
}

# Make sure an X server answers on $1, and start Xvfb when it does not.
# A dead DISPLAY is a proven install hang: the installer waits for a GUI that
# no one will ever see. The started Xvfb is kept, because MT5 needs it later.
#   $1 = display (default :1)   $2 = log file
try_start_xvfb() {
  local display="$1" log="$2" n pid i
  command -v Xvfb >/dev/null 2>&1 || return 1
  # Stop an Xvfb that exists but does not answer, and clear its stale lock.
  if pgrep -f "Xvfb ${display}( |$)" >/dev/null 2>&1; then
    echo "Xvfb for $display runs but does not answer; restarting it."
    pkill -f "Xvfb ${display}( |$)" >/dev/null 2>&1 || true
    sleep 1
  fi
  n="${display#:}"
  if ! pgrep -f "Xvfb ${display}( |$)" >/dev/null 2>&1; then
    if [ -e "/tmp/.X${n}-lock" ] || [ -e "/tmp/.X11-unix/X${n}" ]; then
      echo "Removing the stale X lock of display $display."
      rm -f "/tmp/.X${n}-lock" "/tmp/.X11-unix/X${n}" 2>/dev/null || true
    fi
  fi
  Xvfb "$display" -screen 0 1600x900x24 -nolisten tcp > "$log" 2>&1 &
  pid=$!
  for i in $(seq 1 20); do
    sleep 0.5
    if x_display_alive "$display"; then
      echo "OK: Xvfb started on $display (pid $pid)"
      return 0
    fi
    kill -0 "$pid" 2>/dev/null || break
  done
  echo "ERROR: Xvfb did not start on $display. Last lines of $log:" >&2
  tail -n 20 "$log" >&2 2>/dev/null || true
  return 1
}

ensure_display() {
  local display="${1:-${DISPLAY:-:1}}" log="${2:-/tmp/xvfb.log}"
  if x_display_alive "$display"; then
    echo "OK: X server is alive on $display"
    return 0
  fi
  echo "No X server answers on $display (dead DISPLAY). Starting Xvfb $display."
  try_start_xvfb "$display" "$log"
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
  printf 'wine-staging %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" > "$prefix/$WINE_STAGING_MARKER_NAME" 2>/dev/null || true
}

wine_staging_bootcmd() {
  local _w _b _c _bc _line=""
  _line="$(wine_staging_candidates 2>/dev/null || true)"
  read -r _w _b _c _bc <<< "$_line"
  [ -n "${_b:-}" ] && [ -x "$_b" ] && { printf '%s\n' "$_b"; return 0; }
  printf '%s\n' wineboot
}

# True when the 32-bit Wine build is usable: wine32/i386 installed, or a
# WoW64 shipping binary that does not need it (/opt/wine-staging). Ubuntu
# wine 9.x alone is NOT enough (no syswow64 in fresh prefixes).
wine32_ready() {
  if command -v dpkg >/dev/null 2>&1; then
    dpkg -s wine32 >/dev/null 2>&1 && return 0
    dpkg -s wine32:i386 >/dev/null 2>&1 && return 0
  fi
  # A staging/WoW64 binary builds syswow64 without the wine32 package.
  local bin="${WINE_BIN:-}"
  if [ -n "$bin" ] && [ -x "$bin" ]; then :; else bin="$(command -v wine 2>/dev/null || true)"; fi
  if [ -n "$bin" ]; then
    case "$bin" in *staging*|*wine-staging*) return 0 ;; esac
    # Ask the binary itself: a WoW64 build answers its version fine and is
    # shipped with wine64+wow64; only trust this for a non-9.x build.
    if "$bin" --version 2>/dev/null | grep -qv '^wine-9\.' && "$bin" --version 2>/dev/null | grep -q '^wine-'; then
      return 0
    fi
  fi
  return 1
}

# True when the prefix really works: both parts present and non-empty.
# A leftover empty folder with no syswow64 is NOT configured.
#   $1 = prefix path (default $WINEPREFIX or ~/.wine)
wine_prefix_ready() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  [ -s "$prefix/drive_c/windows/syswow64/kernel32.dll" ] || return 1
  [ -s "$prefix/drive_c/windows/system32/kernel32.dll" ] || return 1
  [ -s "$prefix/system.reg" ] || return 1
  return 0
}

# True when wineboot can actually run on this prefix (not just exist).
# Bounded with timeout when available; a c0000135 failure returns non-zero.
#   $1 = prefix path (default $WINEPREFIX or ~/.wine)
wineboot_works() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  local bootcmd="wineboot"
  local blog="${WINEBOOT_LOG:-${TMPDIR:-/tmp}/wineboot-check.log}"
  if wine_is_staging; then
    local _w _b _c _bc _line=""
    _line="$(wine_staging_candidates 2>/dev/null || true)"
    read -r _w _b _c _bc <<< "$_line"
    [ -n "${_b:-}" ] && [ -x "$_b" ] && bootcmd="$_b"
  fi
  command -v "$bootcmd" >/dev/null 2>&1 || [ -x "$bootcmd" ] || return 1
  if command -v timeout >/dev/null 2>&1; then
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" timeout 300 "$bootcmd" -u >>"$blog" 2>&1
  else
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" "$bootcmd" -u >>"$blog" 2>&1
  fi
}

# Full gate: 32-bit part + prefix files + wineboot really runs.
#   $1 = prefix path
wine_prefix_ok() {
  wine32_ready && wine_prefix_ready "${1:-}" && wineboot_works "${1:-}"
}

# True when this prefix already holds an installed MT5 terminal.
# Such a prefix must never be moved aside: the terminal, its logs and its
# config are good data, and the old repair path lost them (one of the many
# .wine.broken-* folders on the studio).
wine_prefix_has_mt5() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  [ -d "$prefix/drive_c" ] || return 1
  local found
  found="$(find "$prefix/drive_c" -maxdepth 3 -name terminal64.exe -type f 2>/dev/null | head -n 1)"
  [ -n "$found" ]
}

# Backup a broken prefix and rebuild it from scratch. Never deletes:
# the old folder moves to <prefix>.broken.<UTC date-time>.
# When the prefix holds an MT5 terminal, it is repaired in place instead:
# no folder is moved and no installed terminal is lost.
# $1 = prefix path (default $WINEPREFIX or ~/.wine)
# $2 = log file for wineboot output (default /dev/null)
# Returns 0 only when the new prefix really has syswow64/kernel32.dll.
repair_wine_prefix() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  local log="${2:-/dev/null}"
  local stamp backup
  if wine_prefix_has_mt5 "$prefix"; then
    printf 'Keeping the prefix in place: it holds an MT5 terminal (%s).\n' "$prefix"
    if command -v timeout >/dev/null 2>&1; then
      WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" WINEDLLOVERRIDES='mscoree,mshtml=' timeout 300 "$(wine_staging_bootcmd "$prefix")" -u > "$log" 2>&1 || true
    else
      WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" WINEDLLOVERRIDES='mscoree,mshtml=' wineboot -u > "$log" 2>&1 || true
    fi
    [ -f "$prefix/drive_c/windows/syswow64/kernel32.dll" ] || return 1
    if wine_is_staging; then mark_wine_prefix_staging "$prefix"; fi
    return 0
  fi
  stamp="$(date -u '+%Y%m%d%H%M%S')"
  backup="${prefix}.broken.${stamp}"
  # Stop anything using the prefix, so nothing writes into the old folder.
  if command -v wineserver >/dev/null 2>&1; then
    WINEPREFIX="$prefix" wineserver -k >/dev/null 2>&1 || true
  fi
  pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
  sleep 1
  if [ -e "$prefix" ]; then
    mv "$prefix" "$backup" || return 1
    printf 'Backed up the broken Wine prefix: %s -> %s\n' "$prefix" "$backup"
  fi
  mkdir -p "$prefix"
  if command -v timeout >/dev/null 2>&1; then
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" WINEDLLOVERRIDES='mscoree,mshtml=' timeout 300 "$(wine_staging_bootcmd "$prefix")" -u > "$log" 2>&1 || return 1
  else
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" WINEDLLOVERRIDES='mscoree,mshtml=' wineboot -u > "$log" 2>&1 || return 1
  fi
  if wine_is_staging; then mark_wine_prefix_staging "$prefix"; fi
  wine_prefix_ready "$prefix"
}

# Print a plain, actionable reason the prefix is broken. Empty when fine.
#   $1 = prefix path
wine_prefix_problem() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}" how="back it up and rebuild it"
  wine_prefix_has_mt5 "$prefix" && how="repair it in place without moving the MT5 folder"
  if ! wine32_ready; then
    printf 'wine32 is missing (the 32-bit Wine part). Install it first: sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386\n'
    return 0
  fi
  if [ ! -s "$prefix/drive_c/windows/syswow64/kernel32.dll" ]; then
    printf 'the Wine prefix is broken: %s/drive_c/windows/syswow64/kernel32.dll is missing or empty (error c0000135). Run ./drive.sh; it will %s.\n' "$prefix" "$how"
    return 0
  fi
  if [ ! -s "$prefix/drive_c/windows/system32/kernel32.dll" ]; then
    printf 'the Wine prefix is broken: %s/drive_c/windows/system32/kernel32.dll is missing or empty. Run ./drive.sh; it will %s.\n' "$prefix" "$how"
    return 0
  fi
  if ! wineboot_works "$prefix"; then
    if ! wine_is_staging && ! wine_prefix_is_staging "$prefix"; then
    printf 'the Wine prefix was built with old Ubuntu wine, not wine-staging WoW64 (MT5 shows a blank window). Run ./drive.sh; it will rebuild it with wine-staging and %s.\n' "$how"
    return 0
  fi
  printf 'wineboot cannot run on prefix %s (it fails before creating the files). Run ./drive.sh; it will %s.\n' "$prefix" "$how"
    return 0
  fi
  printf ''
}

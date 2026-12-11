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
  command -v wineboot >/dev/null 2>&1 || return 1
  if command -v timeout >/dev/null 2>&1; then
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" timeout 120 wineboot -u >/dev/null 2>&1
  else
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" wineboot -u >/dev/null 2>&1
  fi
}

# Full gate: 32-bit part + prefix files + wineboot really runs.
#   $1 = prefix path
wine_prefix_ok() {
  wine32_ready && wine_prefix_ready "${1:-}" && wineboot_works "${1:-}"
}

# Backup a broken prefix and rebuild it from scratch. Never deletes:
# the old folder moves to <prefix>.broken.<UTC date-time>.
# $1 = prefix path (default $WINEPREFIX or ~/.wine)
# $2 = log file for wineboot output (default /dev/null)
# Returns 0 only when the new prefix really has syswow64/kernel32.dll.
repair_wine_prefix() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  local log="${2:-/dev/null}"
  local stamp backup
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
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" WINEDLLOVERRIDES='mscoree,mshtml=' timeout 300 wineboot -u > "$log" 2>&1 || return 1
  else
    WINEPREFIX="$prefix" WINEARCH="${WINEARCH:-win64}" WINEDLLOVERRIDES='mscoree,mshtml=' wineboot -u > "$log" 2>&1 || return 1
  fi
  wine_prefix_ready "$prefix"
}

# Print a plain, actionable reason the prefix is broken. Empty when fine.
#   $1 = prefix path
wine_prefix_problem() {
  local prefix="${1:-${WINEPREFIX:-$HOME/.wine}}"
  if ! wine32_ready; then
    printf 'wine32 is missing (the 32-bit Wine part). Install it first: sudo dpkg --add-architecture i386 && sudo apt-get update && sudo apt-get install -y wine32:i386\n'
    return 0
  fi
  if [ ! -s "$prefix/drive_c/windows/syswow64/kernel32.dll" ]; then
    printf 'the Wine prefix is broken: %s/drive_c/windows/syswow64/kernel32.dll is missing or empty (error c0000135). Run ./drive.sh; it will back it up and rebuild it by itself.\n' "$prefix"
    return 0
  fi
  if [ ! -s "$prefix/drive_c/windows/system32/kernel32.dll" ]; then
    printf 'the Wine prefix is broken: %s/drive_c/windows/system32/kernel32.dll is missing or empty. Run ./drive.sh; it will back it up and rebuild it by itself.\n' "$prefix"
    return 0
  fi
  if ! wineboot_works "$prefix"; then
    printf 'wineboot cannot run on prefix %s (it fails before creating the files). Run ./drive.sh; it will back it up and rebuild it by itself.\n' "$prefix"
    return 0
  fi
  printf ''
}

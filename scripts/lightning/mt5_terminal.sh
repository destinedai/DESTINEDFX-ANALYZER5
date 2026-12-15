#!/usr/bin/env bash
# Shared MT5 terminal paths and login evidence. Source this file only.
#
# Why this exists (root cause of "MT5 never logs in"):
#   The generic MetaQuotes terminal ships config/servers.dat with only
#   "Copyright MetaQuotes". MT5 connects ONLY to servers listed in
#   servers.dat, so /login: /password: /server:Deriv-Demo are ignored and
#   the log never shows an authorization line. The branded Deriv terminal
#   (deriv5setup.exe from deriv.com) ships the Deriv server list.
#
# Both install folders are supported, Deriv first:
#   C:\Program Files\Deriv MT5      (branded, servers.dat has Deriv-Demo)
#   C:\Program Files\MetaTrader 5   (old generic install, kept untouched)

mt5_install_root() {
  printf '%s\n' "${WINEPREFIX:-$HOME/.wine}/drive_c/Program Files"
}

# Print the install folder of the best installed terminal, or nothing.
mt5_terminal_dir() {
  local prefix root dir
  prefix="${WINEPREFIX:-$HOME/.wine}"
  root="$(mt5_install_root)"
  for dir in "Deriv MT5" "MetaTrader 5" "Deriv-MT5" "Program"; do
    if [ -f "$root/$dir/terminal64.exe" ]; then
      printf '%s\n' "$root/$dir"
      return 0
    fi
  done
  if [ -f "$prefix/drive_c/Program Files/terminal64.exe" ]; then
    printf '%s\n' "$prefix/drive_c/Program Files"
    return 0
  fi
  for dir in "$prefix/drive_c"/*; do
    [ -d "$dir" ] || continue
    if [ -f "$dir/terminal64.exe" ]; then
      printf '%s\n' "$dir"
      return 0
    fi
  done
  return 1
}

# The folder the official Deriv installer must create.
mt5_deriv_dir() {
  printf '%s\n' "$(mt5_install_root)/Deriv MT5"
}

mt5_terminal_exe() {
  local dir
  dir="$(mt5_terminal_dir)" || return 1
  printf '%s\n' "$dir/terminal64.exe"
}

# True when the installed terminal really knows the Deriv servers.
# servers.dat is UTF-16, so read it with strings -e l.
mt5_servers_has_deriv() {
  local dir="${1:-}" dat
  [ -n "$dir" ] || dir="$(mt5_terminal_dir)" || return 1
  dat="$(mt5_servers_dat_in "$dir" 2>/dev/null || true)"
  [ -n "$dat" ] || dat="$dir/config/servers.dat"
  [ -s "$dat" ] || return 1
  strings -e l "$dat" 2>/dev/null | grep -qi 'Deriv' && return 0
  strings -a "$dat" 2>/dev/null | grep -qi 'Deriv'
}

# Every MT5 log file this prefix can have: portable logs (install folder)
# and the normal data folder under AppData.
mt5_log_files() {
  local root dir f
  root="$(mt5_install_root)"
  dir="$(mt5_terminal_dir 2>/dev/null || true)"
  if [ -n "$dir" ]; then
    for f in "$dir"/logs/*.log; do [ -f "$f" ] && printf '%s\n' "$f"; done
  fi
  # This Studio's working terminal is C:\Program, not Program Files.
  for f in "$WINEPREFIX/drive_c/Program/logs"/*.log "$WINEPREFIX/drive_c/Program Files"/*/logs/*.log; do
    [ -f "$f" ] && printf '%s\n' "$f"
  done
  for f in "$WINEPREFIX"/drive_c/users/*/AppData/Roaming/MetaQuotes/Terminal/*/logs/*.log; do
    [ -f "$f" ] && printf '%s\n' "$f"
  done
  return 0
}

# Newest MT5 log file, or nothing.
mt5_latest_log() {
  local files
  files="$(mt5_log_files)"
  [ -n "$files" ] || return 1
  printf '%s\n' "$files" | while IFS= read -r f; do printf '%s %s\n' "$(stat -c %Y "$f" 2>/dev/null || echo 0)" "$f"; done \
    | sort -k1,1n | tail -n 1 | cut -d' ' -f2-
}

# True when a log proves a broker authorization (no password involved).
# MT5 writes:  ...  Network  '<login>': authorized on <Server> through ...
mt5_login_authorized() {
  local f line
  while IFS= read -r f; do
    [ -f "$f" ] || continue
    line="$(tr -d '\0' < "$f" 2>/dev/null | grep -aiE 'authorized on|authorization succeeded|logged in as|login [0-9]{4,}' 2>/dev/null | tail -n 1)"
    case "$line" in
      *uthorized*|*ogged*|*ogin*) printf '%s\n' "$line"; return 0 ;;
    esac
  done <<EOF
$(mt5_log_files)
EOF
  return 1
}

# Last network/login line from the newest log, for a clear error message.
mt5_login_evidence_line() {
  local f
  f="$(mt5_latest_log)" || return 1
  tr -d '\0' < "$f" 2>/dev/null | grep -aiE 'authorized on|login|invalid account|invalid password|account disabled|no connection|failed' 2>/dev/null | tail -n 1
}

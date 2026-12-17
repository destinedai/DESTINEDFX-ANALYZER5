#!/usr/bin/env bash
# Start the Wine MT5 terminal on the VNC desktop (display :1 by default).
#   ./scripts/lightning/start_mt5.sh
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export DISPLAY="${DISPLAY:-:1}"

# wine_owned_bin lives here; it must be defined before the WINE_BIN check.
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# The branded terminal of this broker (MT5_BROKER, default DERIV).
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_terminal.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"
BROKER="$(mt5_broker_norm "${MT5_BROKER:-$(cat "$ROOT/.data/run/active_broker" 2>/dev/null || echo DERIV)}" || true)"
[ -n "$BROKER" ] || BROKER="DERIV"
MODE_UP="$(printf '%s' "${MT5_MODE:-$(cat "$ROOT/.data/run/active_mode" 2>/dev/null || echo DEMO)}" | tr 'a-z' 'A-Z')"
mkdir -p "$ROOT/.data/run"
printf '%s\n' "$BROKER" > "$ROOT/.data/run/active_broker"
printf '%s\n' "$MODE_UP" > "$ROOT/.data/run/active_mode"
# The folder the terminal really lives in: the broker installer may have
# ignored /path: and written "MetaTrader 5" instead.
TERMINAL_DIR="$(mt5_broker_installed_dir "$BROKER" || true)"
if [ -z "$TERMINAL_DIR" ] || [ ! -f "$TERMINAL_DIR/terminal64.exe" ]; then
  echo "$BROKER MT5 is not installed yet. Run: ./drivesh --broker $BROKER"
  exit 1
fi
TERMINAL="$TERMINAL_DIR/terminal64.exe"
# A missing broker label in servers.dat is a warning only. The terminal is
# installed, and MT5 fetches the broker .srv at the first login.
if [ -z "$(mt5_server_labels_in "$TERMINAL_DIR" "$BROKER" 2>/dev/null)" ]; then
  echo "WARNING: $TERMINAL_DIR/config/servers.dat has no $BROKER label yet."
  echo "  MT5 will fetch the broker server list at the first login."
fi
WINE_BIN="$(wine_owned_bin || true)"
if [ -z "$WINE_BIN" ]; then
  echo "ERROR: no wine-staging found. A plain 'wine' must not launch this prefix." >&2
  echo "Run ./drivesh first; it installs WineHQ staging and owns the prefix with it." >&2
  exit 1
fi
export WINE_BIN

# Install and compile the read-only Analyzer feed EA before the terminal opens.
if ! "$ROOT/scripts/lightning/ensure_analyzer_ea.sh" --broker "$BROKER"; then
  echo "WARNING: Analyzer feed EA was not compiled; MT5 will still start." >&2
fi

# Fail fast on a broken prefix (wine32 missing -> no syswow64/kernel32.dll,
# c0000135). Without this check MT5 starts as a ghost process with no
# window and only /health mt5_status.reachable:false shows the failure.
# Launch with the same Wine that built the prefix (staging), never whatever
# "wine" happens to be first in PATH.
wine_launch_path_fix
if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is broken, so MT5 cannot start (no ghost process will be started)." >&2
  echo "Problem: $(wine_prefix_problem "$WINEPREFIX")" >&2
  echo "Fix: run ./drive.sh (it installs WineHQ staging WoW64 first, backs the broken prefix up to ~/.wine.broken.<date>, rebuilds it and reinstalls MT5 by itself)." >&2
  exit 1
fi

# The terminal needs an X server. VNC normally owns :1; start Xvfb if not.
if ! command -v xdpyinfo >/dev/null 2>&1 || ! xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; then
  if command -v Xvfb >/dev/null 2>&1; then
    echo "No X server on $DISPLAY. Starting Xvfb."
    nohup Xvfb "$DISPLAY" -screen 0 1600x900x24 > "$ROOT/.data/logs/xvfb.log" 2>&1 &
    sleep 2
  else
    echo "ERROR: no X server. Install xvfb or start VNC first." >&2
    exit 1
  fi
fi

# Only this broker's terminal counts: all brokers share one prefix and one
# terminal64.exe name, so a plain process match would hide a missing window.
broker_running() {
  local pid
  for pid in $(pgrep -f 'terminal64.exe' 2>/dev/null); do
    tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -qF "$TERMINAL_DIR" && return 0
  done
  return 1
}
if broker_running; then
  echo "$BROKER MT5 is already running on $DISPLAY."
  exit 0
fi

# Broker login by env (MT5_LOGIN / MT5_SERVER / MT5_PASSWORD): the login
# script writes the official MT5 config and starts the terminal with it,
# so no VNC click is needed. Without the env vars it just says what is missing.
if [ -n "${MT5_LOGIN:-}" ] && [ -n "${MT5_SERVER:-}" ] && [ -n "${MT5_PASSWORD:-}" ]; then
  if DISPLAY="$DISPLAY" "$ROOT/scripts/lightning/mt5_login.sh"; then
    exit 0
  fi
  echo "NOTE: MT5 auto-login failed; starting MT5 without it. See .data/logs/mt5.log" >&2
fi

# A dead display is the proven reason the terminal starts no window.
ensure_display "$DISPLAY" "$ROOT/.data/logs/xvfb.log" || exit 1

export WINEARCH="${WINEARCH:-win64}"
echo "Starting MT5 on $DISPLAY"
# Clear the log on each start, so old c0000135 lines never masquerade as
# this start's result.
: > "$ROOT/.data/logs/mt5.log"
nohup "$WINE_BIN" "$TERMINAL" /portable > "$ROOT/.data/logs/mt5.log" 2>&1 &
# Wait for the real window, not just the process (proven ghost failure).
# Up to 30s total; windowactivate once it is found (and again at 25s if
# it only just appeared). No window by 30s = fail with the log tail and
# stop the ghost process.
if command -v xdotool >/dev/null 2>&1; then
  mt5_seen_window=""
  mt5_window_id=""
  for _ in $(seq 1 30); do
    mt5_window_id="$(DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' 2>/dev/null | head -1 || true)"
    if [ -z "$mt5_window_id" ]; then
      for _wid in $(DISPLAY="$DISPLAY" xdotool search --all --onlyvisible '' 2>/dev/null || true); do
        _geom="$(DISPLAY="$DISPLAY" xdotool "$_wid" getwindowgeometry 2>/dev/null || true)"
        _wh="$(printf '%s\n' "$_geom" | grep -oE '[0-9]+x[0-9]+' | head -1 || true)"
        _w="${_wh%%x*}"; _h="${_wh##*x}"
        case "$_w" in ''|*[!0-9]*) continue ;; esac
        case "$_h" in ''|*[!0-9]*) continue ;; esac
        if [ "$_w" -gt 400 ] && [ "$_h" -gt 200 ]; then mt5_window_id="$_wid"; break; fi
      done
    fi
    if [ -n "$mt5_window_id" ]; then mt5_seen_window=1; break; fi
    sleep 1
  done
  if [ -z "$mt5_seen_window" ]; then
    echo "ERROR: MT5 started no window in 30s on $DISPLAY. Last log lines:" >&2
    tail -n 30 "$ROOT/.data/logs/mt5.log" >&2 || true
    # Stop only THIS broker's terminal. A plain pkill also killed the other
    # brokers' terminals, which share the one Wine prefix.
    for _pid in $(pgrep -f 'terminal64.exe' 2>/dev/null); do
      if tr '\0' ' ' < "/proc/$_pid/cmdline" 2>/dev/null | grep -qF "$TERMINAL_DIR"; then
        kill "$_pid" 2>/dev/null || true
      fi
    done
    exit 1
  fi
  DISPLAY="$DISPLAY" xdotool "$mt5_window_id" windowactivate >/dev/null 2>&1 || true
  if command -v xprop >/dev/null 2>&1; then
    echo "MT5 window: $(DISPLAY="$DISPLAY" xprop -id "$mt5_window_id" WM_NAME 2>/dev/null || echo unknown)"
  fi
else
  sleep 5
fi
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started. It is visible in the VNC desktop on $DISPLAY."
else
  echo "MT5 did not start. Last log lines:" >&2
  tail -n 30 "$ROOT/.data/logs/mt5.log" >&2 || true
  exit 1
fi

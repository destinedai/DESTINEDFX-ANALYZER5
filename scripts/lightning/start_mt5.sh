#!/usr/bin/env bash
# Start the Wine MT5 terminal on the VNC desktop (display :1 by default).
#   ./scripts/lightning/start_mt5.sh
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export DISPLAY="${DISPLAY:-:1}"

TERMINAL="$WINEPREFIX/drive_c/Program Files/MetaTrader 5/terminal64.exe"
if [ ! -f "$TERMINAL" ]; then
  echo "MT5 is not installed yet. Run ./scripts/lightning/setup_wine_mt5.sh first."
  exit 1
fi
if ! command -v wine >/dev/null 2>&1; then
  echo "Wine is not installed. Run ./scripts/lightning/setup_wine_mt5.sh first."
  exit 1
fi

# Fail fast on a broken prefix (wine32 missing -> no syswow64/kernel32.dll,
# c0000135). Without this check MT5 starts as a ghost process with no
# window and only /health mt5_status.reachable:false shows the failure.
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
if ! wine_prefix_ok "$WINEPREFIX"; then
  echo "ERROR: the Wine prefix is broken, so MT5 cannot start (no ghost process will be started)." >&2
  echo "Problem: $(wine_prefix_problem "$WINEPREFIX")" >&2
  echo "Fix: run ./drive.sh (it installs wine32:i386 first, backs the broken prefix up to ~/.wine.broken.<date>, rebuilds it and reinstalls MT5 by itself)." >&2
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

if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 is already running on $DISPLAY."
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

echo "Starting MT5 on $DISPLAY"
nohup wine "$TERMINAL" > "$ROOT/.data/logs/mt5.log" 2>&1 &
sleep 5
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started. It is visible in the VNC desktop."
else
  echo "MT5 did not start. See $ROOT/.data/logs/mt5.log" >&2
  exit 1
fi

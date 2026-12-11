#!/usr/bin/env bash
# Unstick Wine and the Bridge after a health loop. Run: ./scripts/lightning/unstick.sh
#
# Proven failure: looping wineboot.exe / rundll32 (wine.inf) / winedbg
# processes (started by the old /health wineboot probe) block the Bridge
# and collide with MT5. This script kills ONLY those loop processes and
# keeps the running MT5 terminal (terminal64.exe) alive, then restarts
# the Bridge by its exact PID on the port with the Wine env set.
set -uo pipefail

# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

export DISPLAY="${DISPLAY:-:1}"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"

kill_pattern_matching() {
  # $1 = plain-word label, rest = pkill -f patterns (exact processes only).
  local label="$1"; shift
  local found=0 pattern pid
  for pattern in "$@"; do
    for pid in $(pgrep -f "$pattern" 2>/dev/null || true); do
      [ "$pid" = "$$" ] && continue
      if kill "$pid" 2>/dev/null; then
        echo "unstick: stopped $label (PID $pid)"
        found=1
      fi
    done
  done
  sleep 1
  for pattern in "$@"; do
    for pid in $(pgrep -f "$pattern" 2>/dev/null || true); do
      [ "$pid" = "$$" ] && continue
      kill -9 "$pid" 2>/dev/null || true
      echo "unstick: force-stopped leftover $label (PID $pid)"
      found=1
    done
  done
  return 0
}

echo "unstick: looking for stuck wineboot / rundll32 wine.inf / winedbg loops..."
# Only the loop processes. terminal64.exe is NEVER matched here.
kill_pattern_matching "wineboot.exe" 'wineboot\.exe'
kill_pattern_matching "rundll32 wine.inf" 'rundll32(\.exe)?.*wine\.inf'
kill_pattern_matching "winedbg" 'winedbg(\.exe)?'

if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "unstick: terminal64.exe (MT5) kept running, as it should be."
else
  echo "unstick: MT5 is not running right now. Start it with ./drive.sh or ./scripts/lightning/start_mt5.sh."
fi

echo "unstick: restarting the Bridge by exact PID from port $BRIDGE_PORT..."
stop_bridge_by_port
if start_bridge_bg; then
  echo "unstick: Bridge answers on $BRIDGE_PORT."
  if bridge_health_current; then
    echo "unstick: Bridge runs current code (prefix_problem and wine32_present present)."
  else
    echo "unstick: WARNING Bridge health does not show the current fields yet. See $LOGS/bridge.log" >&2
  fi
else
  echo "unstick: ERROR Bridge did not answer. Last log lines:" >&2
  tail -n 20 "$LOGS/bridge.log" >&2 || true
  exit 1
fi
echo "unstick: done. Check: curl -s http://127.0.0.1:$BRIDGE_PORT/health | head -c 400"

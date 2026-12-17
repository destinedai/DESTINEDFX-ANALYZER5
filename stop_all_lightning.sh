#!/usr/bin/env bash
# Stop Bridge, auto-wake, VNC, noVNC and MT5. Data and keys stay in .data/.
#   ./stop_all_lightning.sh
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/scripts/lightning/common.sh"

stop_pid() {
  local name="$1" file="$RUN/$1.pid"
  if pid_alive "$file"; then
    local pid
    pid="$(cat "$file")"
    echo "Stopping $name ($pid)"
    kill "$pid" 2>/dev/null || true
    sleep 1
    kill -9 "$pid" 2>/dev/null || true
  fi
  rm -f "$file"
}

KEEP_MT5="${KEEP_MT5:-0}"
stop_pid autowake
stop_pid keepalive
stop_pid bridge
if [ "$KEEP_MT5" = "1" ]; then
  echo "Keeping MT5/Wine untouched (KEEP_MT5=1)."
else
  stop_pid mt5
fi
stop_pid vnc

rm -f "$RUN/vnc.started" "$RUN/health_fails" "$RUN/app-start-mt5.pid"
# Stale advisory-lock files are safe to remove: the kernel lock dies with the
# old process. Never touch .data/bridge.sqlite3, .data/secrets or the Wine prefix.
rm -f "$RUN"/*.lock "$RUN/mt5.started" "$DATA/runtime/mt5.started" 2>/dev/null || true
if [ "$KEEP_MT5" = "1" ]; then
  if ! pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
    rm -f "$RUN/mt5.started"
  fi
else
  rm -f "$RUN/mt5.started"
fi

fuser -k "${NOVNC_PORT}/tcp" >/dev/null 2>&1 || true
fuser -k "${BRIDGE_PORT}/tcp" >/dev/null 2>&1 || true

if command -v vncserver >/dev/null 2>&1; then
  vncserver -kill :1 >/dev/null 2>&1 || true
fi
if [ "$KEEP_MT5" != "1" ]; then
  pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
fi

echo "Stopped. The database, keys and pairing stay in $DATA."

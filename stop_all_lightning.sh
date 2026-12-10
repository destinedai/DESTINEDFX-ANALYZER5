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

stop_pid autowake
stop_pid keepalive
stop_pid bridge
stop_pid mt5
stop_pid vnc

rm -f "$RUN/vnc.started" "$RUN/mt5.started" "$RUN/health_fails"

fuser -k "${NOVNC_PORT}/tcp" >/dev/null 2>&1 || true
fuser -k "${BRIDGE_PORT}/tcp" >/dev/null 2>&1 || true

if command -v vncserver >/dev/null 2>&1; then
  vncserver -kill :1 >/dev/null 2>&1 || true
fi
pkill -f 'terminal64.exe' >/dev/null 2>&1 || true

echo "Stopped. The database, keys and pairing stay in $DATA."

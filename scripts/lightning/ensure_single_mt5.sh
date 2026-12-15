#!/usr/bin/env bash
# Keep one MT5 terminal: FBS /Program-FBS wins; only Deriv /Program is stopped.
# Never kills FBS, never runs pkill/wineserver -k, never touches credentials.
set -uo pipefail
shopt -s nocasematch

ROOT="$(cd "$(dirname "$(readlink -f "$0")")/../.." && pwd)"
PORT="${MCP_PORT:-22346}"
WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
FBS_PID=""
DERIV_PID=""
DERIV_STOP="not-needed"

PS_OUTPUT="${MCP_PS_OUTPUT:-$(ps -eo pid=,args= 2>/dev/null || true)}"
while read -r pid args; do
  case "$args" in *terminal64.exe*) ;; *) continue ;; esac
  norm="${args//\\//}"
  case "$norm" in
    *"/Program-FBS/"*) [ -n "$FBS_PID" ] || FBS_PID="$pid" ;;
    *"/Program/"*) [ -n "$DERIV_PID" ] || DERIV_PID="$pid" ;;
  esac
done <<< "$PS_OUTPUT"

pid_alive() {
  [ -d "/proc/$1" ] || return 1
  state="$(awk '{print $3}' "/proc/$1/stat" 2>/dev/null || true)"
  [ "$state" = "Z" ] && return 1
  kill -0 "$1" 2>/dev/null
}

if [ -n "$FBS_PID" ] && [ -n "$DERIV_PID" ] && [ "$FBS_PID" != "$DERIV_PID" ]; then
  echo "Both terminals: FBS=$FBS_PID Deriv=$DERIV_PID; stopping Deriv only" >&2
  if kill -TERM "$DERIV_PID" 2>/dev/null; then
    DERIV_STOP="stopped"
    for _ in $(seq 1 10); do
      pid_alive "$DERIV_PID" || break
      sleep 1
    done
    if pid_alive "$DERIV_PID"; then
      DERIV_STOP="timeout"
      echo "Deriv PID $DERIV_PID did not exit after SIGTERM; not killing FBS" >&2
    fi
  else
    DERIV_STOP="failed"
  fi
fi

port_pid() {
  local pid=""
  if command -v ss >/dev/null 2>&1; then
    pid="$(ss -ltnp 2>/dev/null | awk -v p=":${PORT}" 'index($4,p)>0' | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2 || true)"
  fi
  if [ -z "$pid" ] && command -v lsof >/dev/null 2>&1; then
    pid="$(lsof -t -iTCP:"$PORT" -sTCP:LISTEN 2>/dev/null | head -1 || true)"
  fi
  if [ -z "$pid" ] && command -v fuser >/dev/null 2>&1; then
    pid="$(fuser -n tcp "$PORT" 2>/dev/null | tr -s ' ' '\n' | grep -E '^[0-9]+$' | head -1 || true)"
  fi
  printf '%s\n' "$pid"
}

PORT_PID="$(port_pid)"
if [ -z "$PORT_PID" ]; then
  PORT_OWNER="free"
elif [ "$PORT_PID" = "$FBS_PID" ]; then
  PORT_OWNER="fbs"
elif [ "$PORT_PID" = "$DERIV_PID" ]; then
  PORT_OWNER="deriv"
else
  PORT_OWNER="unknown"
fi

BIND_ERROR="no"
for dir in "$WINEPREFIX/drive_c/Program-FBS/logs" "$WINEPREFIX/drive_c/Program Files"/*FBS*/logs; do
  [ -d "$dir" ] || continue
  if cat "$dir"/*.log 2>/dev/null | tr -d '\0' | grep -aqE "MCP bind error.*(${PORT}|10048|EADDRINUSE)"; then
    BIND_ERROR="yes"
    break
  fi
done

printf 'FBS_PID=%s\n' "$FBS_PID"
printf 'DERIV_PID=%s\n' "$DERIV_PID"
printf 'PORT=%s\n' "$PORT"
printf 'PORT_PID=%s\n' "$PORT_PID"
printf 'PORT_OWNER=%s\n' "$PORT_OWNER"
printf 'DERIV_STOP=%s\n' "$DERIV_STOP"
printf 'FBS_BIND_ERROR=%s\n' "$BIND_ERROR"

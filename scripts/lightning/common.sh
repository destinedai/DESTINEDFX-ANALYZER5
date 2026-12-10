#!/usr/bin/env bash
# Shared paths and helpers for the Lightning scripts. Source this file only.

ROOT="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)"
DATA="${BRIDGE_DATA_DIR:-$ROOT/.data}"
LOGS="$DATA/logs"
RUN="$DATA/run"
SECRETS="$DATA/secrets"
BRIDGE_PORT="${BRIDGE_PORT:-8000}"
VNC_PORT="${VNC_PORT:-5901}"
NOVNC_PORT="${NOVNC_PORT:-6080}"
PUBLIC_URL_FILE="$DATA/bridge_public_url.txt"
PAIRING_FILE="$DATA/pairing/pairing.json"
KEEPALIVE_SECONDS="${KEEPALIVE_SECONDS:-60}"
HEALTH_FAIL_LIMIT="${HEALTH_FAIL_LIMIT:-3}"
export KEEPALIVE_SECONDS HEALTH_FAIL_LIMIT BRIDGE_PORT VNC_PORT NOVNC_PORT
export SKIP_VENV="${SKIP_VENV:-0}" USE_CONDA="${USE_CONDA:-0}"

mkdir -p "$LOGS" "$RUN" "$SECRETS" "$DATA/pairing"
chmod 700 "$SECRETS" 2>/dev/null || true

log() { printf '%s %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$*"; }

# One Python for every script. Lightning blocks venv, so use the python that
# lightning_setup.sh chose, then an old venv, then the host python.
bridge_python() {
  local marked="$DATA/python_bin"
  if [ -s "$marked" ]; then
    local marked_py
    marked_py="$(cat "$marked")"
    if [ -n "$marked_py" ] && [ -x "$marked_py" ]; then
      printf '%s\n' "$marked_py"
      return 0
    fi
  fi
  if [ -x "$ROOT/.venv-bridge/bin/python" ]; then
    printf '%s\n' "$ROOT/.venv-bridge/bin/python"
    return 0
  fi
  command -v python || command -v python3
}

bridge_python_ready() {
  local py
  py="$(bridge_python)" || return 1
  [ -n "$py" ] && "$py" -c 'import fastapi, uvicorn' >/dev/null 2>&1
}

bridge_health() { curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/health" 2>/dev/null; }
bridge_ok() { bridge_health | grep -q '"status":"ok"'; }

pid_alive() {
  local file="$1"
  [ -s "$file" ] || return 1
  local pid
  pid="$(cat "$file")"
  [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null
}

write_pid() { printf '%s\n' "$2" > "$RUN/$1.pid"; }

public_url() {
  local url="${BRIDGE_PUBLIC_URL:-${LIGHTNING_PUBLIC_URL:-}}"
  if [ -n "$url" ]; then printf '%s\n' "${url%/}"; return 0; fi
  [ -s "$PUBLIC_URL_FILE" ] && cat "$PUBLIC_URL_FILE"
}

save_public_url() {
  local url="${1:-${BRIDGE_PUBLIC_URL:-${LIGHTNING_PUBLIC_URL:-}}}"
  [ -n "$url" ] || return 0
  case "$url" in http://*|https://*) ;; *) return 1 ;; esac
  printf '%s\n' "${url%/}" > "$PUBLIC_URL_FILE"
  chmod 600 "$PUBLIC_URL_FILE"
}

start_bridge_bg() {
  if bridge_ok; then
    log "Bridge already answers on $BRIDGE_PORT"
    return 0
  fi
  log "Starting Bridge on $BRIDGE_PORT"
  nohup "$ROOT/start_bridge_lightning.sh" >> "$LOGS/bridge.log" 2>&1 &
  write_pid bridge $!
  for _ in $(seq 1 60); do
    bridge_ok && return 0
    sleep 1
  done
  return 1
}

start_vnc_bg() {
  if pgrep -f 'Xtigervnc.*:1' >/dev/null 2>&1; then
    log "VNC already runs on $VNC_PORT"
    return 0
  fi
  log "Starting VNC and noVNC"
  nohup "$ROOT/scripts/lightning/start_vnc.sh" >> "$LOGS/vnc.log" 2>&1 &
  write_pid vnc $!
  return 0
}

start_mt5_bg() {
  if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
    log "MT5 already runs"
    return 0
  fi
  log "Starting MT5"
  nohup "$ROOT/scripts/lightning/start_mt5.sh" >> "$LOGS/mt5.log" 2>&1 &
  write_pid mt5 $!
  return 0
}

start_autowake_bg() {
  if pid_alive "$RUN/autowake.pid"; then
    log "Auto-wake already runs"
    return 0
  fi
  log "Starting auto-wake supervisor"
  nohup "$ROOT/scripts/lightning/autowake.sh" >> "$LOGS/autowake.log" 2>&1 &
  write_pid autowake $!
  return 0
}

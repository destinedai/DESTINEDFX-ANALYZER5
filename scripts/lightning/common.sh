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
# Load Studio/.env values the user already set (MT5_DEMO_*, MT5_LIVE_*,
# MT5_LOGIN/SERVER/PASSWORD). Existing environment wins. Never print values.
if [ -f "$ROOT/.env" ]; then
  while IFS= read -r _env_line || [ -n "$_env_line" ]; do
    case "$_env_line" in ''|'#'*) continue ;; esac
    _env_line="${_env_line#export }"
    case "$_env_line" in *=*) ;; *) continue ;; esac
    _env_key="${_env_line%%=*}"; _env_val="${_env_line#*=}"
    _env_key="$(printf '%s' "$_env_key" | tr -d ' \t\r')"
    _env_val="${_env_val%\"}"; _env_val="${_env_val#\"}"
    _env_val="${_env_val%\'}"; _env_val="${_env_val#\'}"
    case "$_env_key" in ''|*[!A-Za-z0-9_]*) continue ;; esac
    if [ -z "${!_env_key:-}" ]; then export "$_env_key=$_env_val"; fi
  done < "$ROOT/.env"
  unset _env_line _env_key _env_val
fi
# Demo/Live env names -> the one login the terminal uses this run.
# Mode: MT5_MODE=live uses Live vars, otherwise Demo vars. Defaults per spec.
MT5_MODE="${MT5_MODE:-demo}"
case "$MT5_MODE" in live|LIVE) MT5_MODE="live" ;; *) MT5_MODE="demo" ;; esac
export MT5_MODE
if [ "$MT5_MODE" = "live" ]; then
  export MT5_LOGIN="${MT5_LOGIN:-${MT5_LIVE_LOGIN:-}}"
  export MT5_SERVER="${MT5_SERVER:-${MT5_LIVE_SERVER:-Deriv-Live}}"
  export MT5_PASSWORD="${MT5_PASSWORD:-${MT5_LIVE_PASSWORD:-}}"
else
  export MT5_LOGIN="${MT5_LOGIN:-${MT5_DEMO_LOGIN:-}}"
  export MT5_SERVER="${MT5_SERVER:-${MT5_DEMO_SERVER:-Deriv-Demo}}"
  export MT5_PASSWORD="${MT5_PASSWORD:-${MT5_DEMO_PASSWORD:-}}"
fi
export MT5_DEMO_LOGIN="${MT5_DEMO_LOGIN:-202933884}"
export MT5_DEMO_SERVER="${MT5_DEMO_SERVER:-Deriv-Demo}"
export MT5_LIVE_SERVER="${MT5_LIVE_SERVER:-Deriv-Live}"


mkdir -p "$LOGS" "$RUN" "$SECRETS" "$DATA/pairing"
chmod 700 "$SECRETS" 2>/dev/null || true

# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"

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

public_url_host() {
  # Host part of a URL (or a bare host). Empty when nothing useful is there.
  printf '%s' "${1#*://}" | sed 's#/.*##; s#:[0-9]*$##'
}

public_url_from_env() {
  # Build the real public origin (port included) from env only. Never guess.
  # BRIDGE_PUBLIC_URL / LIGHTNING_PUBLIC_URL first, then VSCODE_PROXY_URI with
  # {{port}} replaced by 8000, then LIGHTNING_CLOUDSPACE_HOST (studios.litng.ai).
  # Prints nothing when no env gives a URL.
  local url="${BRIDGE_PUBLIC_URL:-${LIGHTNING_PUBLIC_URL:-}}"
  if [ -n "$url" ]; then printf '%s\n' "${url%/}"; return 0; fi
  local proxy="${VSCODE_PROXY_URI:-}"
  if [ -n "$proxy" ]; then
    local built="${proxy//'{{port}}'/$BRIDGE_PORT}"
    case "$built" in https://*) printf '%s\n' "${built%/}"; return 0 ;; esac
  fi
  local host="${LIGHTNING_CLOUDSPACE_HOST:-}"
  local short="${host%%.*}"
  if [ -n "$short" ]; then
    printf 'https://%s-%s.studios.litng.ai\n' "$BRIDGE_PORT" "$short"
    return 0
  fi
  return 1
}

public_url_resolves() {
  # True when the host part of $1 resolves by DNS (getent, else nslookup).
  local host
  host="$(public_url_host "$1")"
  [ -n "$host" ] || return 1
  if command -v getent >/dev/null 2>&1; then
    getent hosts "$host" >/dev/null 2>&1 && return 0
  fi
  if command -v nslookup >/dev/null 2>&1; then
    nslookup "$host" 2>/dev/null | grep -qE '^Address: ' && return 0
  fi
  return 1
}

public_url() {
  # Saved URL first, but only when it resolves. A saved URL that does not
  # resolve (was guessed, or the host changed) is dropped, never printed.
  local built=""
  if [ -s "$PUBLIC_URL_FILE" ]; then
    local saved
    saved="$(cat "$PUBLIC_URL_FILE" | tr -d ' \n')"
    if [ -n "$saved" ] && public_url_resolves "$saved"; then
      printf '%s\n' "${saved%/}"; return 0
    fi
    # Saved URL does not resolve: drop it, then try the env-built URL.
    rm -f "$PUBLIC_URL_FILE" 2>/dev/null || true
  fi
  built="$(public_url_from_env || true)"
  if [ -n "$built" ]; then
    if public_url_resolves "$built"; then
      save_public_url "$built" || true
    fi
    printf '%s\n' "$built"; return 0
  fi
  return 1
}

save_public_url() {
  local url="${1:-${BRIDGE_PUBLIC_URL:-${LIGHTNING_PUBLIC_URL:-}}}"
  [ -n "$url" ] || return 0
  case "$url" in http://*|https://*) ;; *) return 1 ;; esac
  printf '%s\n' "${url%/}" > "$PUBLIC_URL_FILE"
  chmod 600 "$PUBLIC_URL_FILE"
}

bridge_health_current() {
  # True only when the running Bridge is the current code: its /health
  # wine_status carries prefix_problem and wine32_present. An old Bridge
  # (one that still ran the wineboot probe in /health) lacks both fields.
  local body
  body="$(bridge_health)"
  printf '%s' "$body" | grep -q '"prefix_problem"'
}

bridge_pid_on_port() {
  # Exact PID listening on the Bridge port: ss first, then lsof.
  local pid=""
  if command -v ss >/dev/null 2>&1; then
    pid="$(ss -tlnp 2>/dev/null | grep ":$BRIDGE_PORT " | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2 || true)"
  fi
  if [ -z "$pid" ] && command -v lsof >/dev/null 2>&1; then
    pid="$(lsof -t -i ":$BRIDGE_PORT" 2>/dev/null | head -1 || true)"
  fi
  printf '%s\n' "$pid"
}

stop_bridge_by_port() {
  # Stop the Bridge by its exact PID on the port. Never pkill -f
  # bridge/app.py: uvicorn runs as bridge.app:app, so that pattern
  # never matches and the old Bridge keeps the port.
  local pid
  pid="$(bridge_pid_on_port)"
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    log "Stopping old Bridge (exact PID $pid on port $BRIDGE_PORT)"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 10); do
      kill -0 "$pid" 2>/dev/null || return 0
      sleep 1
    done
    kill -9 "$pid" 2>/dev/null || true
    sleep 1
  fi
  return 0
}

start_bridge_bg() {
  export DISPLAY="${DISPLAY:-:1}"
  export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
  export WINEARCH="${WINEARCH:-win64}"
  if bridge_ok; then
    if bridge_health_current; then
      log "Bridge already answers on $BRIDGE_PORT (current code)"
      return 0
    fi
    log "Bridge runs old code (health lacks prefix_problem/wine32_present). Restarting it by exact PID."
    stop_bridge_by_port
  fi
  log "Starting Bridge on $BRIDGE_PORT (DISPLAY=$DISPLAY WINEPREFIX=$WINEPREFIX WINEARCH=$WINEARCH, 1 worker)"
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

start_registrar_bg() {
  if pgrep -f 'registrar_loop.sh' >/dev/null 2>&1; then
    log "Registrar already runs"
    return 0
  fi
  log "Starting registrar loop"
  nohup "$ROOT/scripts/lightning/registrar_loop.sh" >> "$LOGS/registrar.log" 2>&1 &
  write_pid registrar $!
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

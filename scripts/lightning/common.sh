#!/usr/bin/env bash
# Shared paths and helpers for the Lightning scripts. Source this file only.

ROOT="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/../.." && pwd)"
DATA="${BRIDGE_DATA_DIR:-$ROOT/.data}"
LOGS="$DATA/logs"
RUN="$DATA/run"
SECRETS="$DATA/secrets"
BRIDGE_PORT="${BRIDGE_PORT:-8000}"
[ -n "$BRIDGE_PORT" ] || BRIDGE_PORT=8000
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
  export MT5_SERVER="${MT5_SERVER:-${MT5_LIVE_SERVER:-}}"
  export MT5_PASSWORD="${MT5_PASSWORD:-${MT5_LIVE_PASSWORD:-}}"
else
  export MT5_LOGIN="${MT5_LOGIN:-${MT5_DEMO_LOGIN:-}}"
  export MT5_SERVER="${MT5_SERVER:-${MT5_DEMO_SERVER:-}}"
  export MT5_PASSWORD="${MT5_PASSWORD:-${MT5_DEMO_PASSWORD:-}}"
fi
# No account number is built in. A hard-coded demo login would log a stranger
# in when the login file has no Login= of its own. Only the owner's value is used.
export MT5_DEMO_LOGIN="${MT5_DEMO_LOGIN:-}"
export MT5_DEMO_SERVER="${MT5_DEMO_SERVER:-}"
export MT5_LIVE_SERVER="${MT5_LIVE_SERVER:-}"


mkdir -p "$LOGS" "$RUN" "$SECRETS" "$DATA/pairing"
chmod 700 "$SECRETS" 2>/dev/null || true

# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/wine_prefix.sh"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/mt5_brokers.sh"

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

# True only when THIS broker's terminal is running. All brokers share one
# prefix and one terminal64.exe name.
broker_terminal_running() {
  local broker="${1:-${MT5_BROKER:-DERIV}}" dir pid
  dir="$(mt5_broker_installed_dir "$broker" 2>/dev/null || true)"
  [ -n "$dir" ] || return 1
  for pid in $(pgrep -f 'terminal64\.exe' 2>/dev/null); do
    tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null | grep -qF "$dir" && return 0
  done
  return 1
}

public_url_host() {
  # Host part of a URL (or a bare host). Empty when nothing useful is there.
  printf '%s' "${1#*://}" | sed 's#/.*##; s#:[0-9]*$##'
}

public_url_from_env() {
  local port="${BRIDGE_PORT:-8000}"
  [ -n "$port" ] || port=8000
  local host="${LIGHTNING_CLOUDSPACE_HOST:-}"
  if [ -n "$host" ]; then
    local short="${host%%.*}"
    if [ -n "$short" ]; then
      printf 'https://%s-%s.studios.litng.ai
' "$port" "$short"
      return 0
    fi
  fi
  local url="${BRIDGE_PUBLIC_URL:-${LIGHTNING_PUBLIC_URL:-}}"
  if [ -n "$url" ]; then printf '%s
' "${url%/}"; return 0; fi
  local proxy="${VSCODE_PROXY_URI:-}"
  case "$proxy" in *platform.lightning.ai*|*web-ui*) proxy="";; esac
  if [ -n "$proxy" ]; then
    local built="${proxy//'{{port}}'/$port}"
    case "$built" in https://*) printf '%s
' "${built%/}"; return 0;; esac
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
  # True only when the running Bridge reports the current health schema.
  # The old check looked for prefix_problem/wine32_present, which the current
  # /health never returned, so every supervisor cycle restarted a healthy
  # Bridge. health_schema is the stable marker.
  local body
  body="$(bridge_health)"
  printf '%s' "$body" | grep -q '"health_schema":2'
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
    log "Bridge runs old code (health lacks health_schema 2). Restarting it by exact PID."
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

prune_stale_pids() {
  # Remove pidfiles whose process is gone (or pid reused by an unrelated
  # command) so status/autostart never trust a stale pid.
  local f pid cmd
  for f in "$RUN"/*.pid; do
    [ -e "$f" ] || continue
    pid="$(cat "$f" 2>/dev/null || true)"
    if [ -z "$pid" ] || ! kill -0 "$pid" 2>/dev/null; then
      rm -f "$f"; log "Pruned stale pidfile $f (pid=${pid:-none})"; continue
    fi
    cmd="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true)"
    case "$(basename "$f" .pid)" in
      vnc) case "$cmd" in *Xvnc*|*Xtigervnc*|*x11vnc*) ;; *) rm -f "$f"; log "Pruned reused vnc pidfile (pid=$pid)";; esac;;
      telegram) case "$cmd" in *telegram_runner*) ;; *) rm -f "$f"; log "Pruned reused telegram pidfile (pid=$pid)";; esac;;
      bridge) case "$cmd" in *uvicorn*bridge*) ;; *) rm -f "$f"; log "Pruned reused bridge pidfile (pid=$pid)";; esac;;
    esac
  done
}

start_telegram_bg() {
  # Telegram checklist runner autostart (2026-12-27: runner was dead with
  # only a stale pidfile; nothing relaunched it on studio start).
  if pgrep -f 'telegram_runner\.py' >/dev/null 2>&1; then
    log "Telegram runner already runs"
    write_pid telegram "$(pgrep -f 'telegram_runner\.py' | head -1)"
    return 0
  fi
  local py; py="$(bridge_python)"
  log "Starting Telegram runner ($py bridge/telegram_runner.py)"
  nohup "$py" "$ROOT/bridge/telegram_runner.py" >> "$LOGS/telegram-runner.log" 2>&1 &
  write_pid telegram $!
  mkdir -p /data/home/telegram_journal 2>/dev/null || true
  printf '%s\n' "$!" > /data/home/telegram_journal/runner.pid 2>/dev/null || true
  return 0
}

start_vnc_bg() {
  # InstaBox desktop is Xvnc (not Xtigervnc): the old check never matched,
  # so every autowake pass relaunched start_vnc -> attach_vnc -> x11vnc
  # missing error loop. Any live X/VNC server on :1 means done.
  local vnc_pid
  vnc_pid="$(pgrep -f 'Xvnc :1|Xtigervnc.*:1|x11vnc.*:1' | head -1 || true)"
  if [ -n "$vnc_pid" ]; then
    log "VNC already runs on $VNC_PORT (pid=$vnc_pid)"
    write_pid vnc "$vnc_pid"
    return 0
  fi
  log "Starting VNC and noVNC"
  nohup "$ROOT/scripts/lightning/start_vnc.sh" >> "$LOGS/vnc.log" 2>&1 &
  write_pid vnc $!
  return 0
}

start_mt5_bg() {
  if broker_terminal_running "${MT5_BROKER:-DERIV}"; then
    log "${MT5_BROKER:-DERIV} MT5 already runs"
    return 0
  fi
  log "Starting ${MT5_BROKER:-DERIV} MT5"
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

# MetaEditor on Linux/Wine is case-sensitive: the real FBS file is
# MetaEditor64.exe. Prefer the exact case in the terminal folder, then search
# case-insensitively in the terminal and the prefix before giving up.
find_metaeditor_exe() {
  local dir="${1:-}" candidate found root prefix
  if [ -n "$dir" ]; then
    for candidate in "$dir/MetaEditor64.exe" "$dir/MetaEditor.exe"; do
      [ -f "$candidate" ] && { printf '%s\n' "$candidate"; return 0; }
    done
    found="$(find "$dir" -maxdepth 2 -type f -iname 'metaeditor*.exe' 2>/dev/null | head -n 1 || true)"
    [ -n "$found" ] && { printf '%s\n' "$found"; return 0; }
  fi
  while IFS= read -r prefix; do
    [ -n "$prefix" ] || continue
    for root in "$prefix/drive_c/Program Files" "$prefix/drive_c/Program" "$prefix/drive_c"; do
      [ -d "$root" ] || continue
      for candidate in "$root/MetaEditor64.exe" "$root/MetaEditor.exe"; do
        [ -f "$candidate" ] && { printf '%s\n' "$candidate"; return 0; }
      done
      for candidate in "$root"/*/MetaEditor64.exe "$root"/*/MetaEditor.exe; do
        [ -f "$candidate" ] && { printf '%s\n' "$candidate"; return 0; }
      done
      found="$(find "$root" -maxdepth 4 -type f -iname 'metaeditor*.exe' 2>/dev/null | head -n 1 || true)"
      [ -n "$found" ] && { printf '%s\n' "$found"; return 0; }
    done
  done <<EOF
$(mt5_wine_prefixes)
EOF
  return 1
}

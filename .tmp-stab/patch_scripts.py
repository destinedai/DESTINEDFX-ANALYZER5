import pathlib, sys
ROOT = pathlib.Path(sys.argv[1])
def edit(rel, pairs):
    p = ROOT/rel; s = p.read_text()
    for old, new in pairs:
        assert s.count(old) == 1, (rel, s.count(old), old[:80])
        s = s.replace(old, new, 1)
    p.write_text(s); print("edited", rel, len(s))

# ---- common.sh: current-code check, exact-PID stop, env on start ----
edit("scripts/lightning/common.sh", [(
'''start_bridge_bg() {
  if bridge_ok; then
    log "Bridge already answers on $BRIDGE_PORT"
    return 0
  fi
  log "Starting Bridge on $BRIDGE_PORT"''',
'''bridge_health_current() {
  # True only when the running Bridge is the current code: its /health
  # wine_status carries prefix_problem and wine32_present. An old Bridge
  # (one that still ran the wineboot probe in /health) lacks both fields.
  local body
  body="$(bridge_health)"
  printf '%s' "$body" | grep -q '"prefix_problem"' && printf '%s' "$body" | grep -q '"wine32_present"'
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
  printf '%s\\n' "$pid"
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
  log "Starting Bridge on $BRIDGE_PORT (DISPLAY=$DISPLAY WINEPREFIX=$WINEPREFIX WINEARCH=$WINEARCH, 1 worker)"''')])

# ---- start_bridge_lightning.sh: workers 1 + env + memory note ----
edit("start_bridge_lightning.sh", [
('''export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"''',
'''export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"
# Wine/MT5 env, so the Bridge reports the real prefix and display (:1).
export DISPLAY="${DISPLAY:-:1}"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"
# One worker only: the Bridge keeps its state in one process. Note: the
# code-server extensionHost in this studio can take about 10 GB of RAM;
# if the box runs out of memory, that host process is the first suspect.
echo "Note: Bridge runs with --workers 1. The code-server extensionHost can use about 10 GB RAM on this studio; watch free memory if the Bridge is slow."'''),
('''exec "$PYTHON_BIN" -m uvicorn bridge.app:app \\
  --host 0.0.0.0 --port "$BRIDGE_PORT" \\
  --proxy-headers --forwarded-allow-ips "*"''',
'''exec "$PYTHON_BIN" -m uvicorn bridge.app:app \\
  --host 0.0.0.0 --port "$BRIDGE_PORT" --workers 1 \\
  --proxy-headers --forwarded-allow-ips "*"''')])

# ---- drive.sh: env exports + low-memory warning in Step 4 ----
edit("drive.sh", [
('''export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"''',
'''export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"
# Wine/MT5 env for every child (Bridge included). The Bridge must report
# display :1 and the real prefix; a missing DISPLAY made /health lie.
export DISPLAY="${DISPLAY:-:1}"
export WINEPREFIX="${WINEPREFIX:-$HOME/.wine}"
export WINEARCH="${WINEARCH:-win64}"'''),
('''step "4/8 Bridge on port $BRIDGE_PORT"
if start_bridge_bg; then''',
'''step "4/8 Bridge on port $BRIDGE_PORT"
# Low-memory warning: on this studio the code-server extensionHost can
# take about 10 GB of RAM and starve the Bridge (health times out).
FREE_KB="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo 2>/dev/null || true)"
case "$FREE_KB" in
  ''|*[!0-9]*) ;;
  *)
    if [ "$FREE_KB" -lt 1048576 ]; then
      warn "Low memory: less than 1 GB free now. The code-server extensionHost uses about 10 GB here; if the Bridge is slow or health times out, close unused editor windows/extensions first."
    else
      ok "memory free: $((FREE_KB / 1024)) MB available"
    fi
    ;;
esac
if start_bridge_bg; then''')])

# ---- mt5_login.sh: clear log, wait for the window, fail with tail ----
edit("scripts/lightning/mt5_login.sh", [(
'''export WINEPREFIX DISPLAY="${DISPLAY:-:1}"
echo "Starting MT5 with login $LOGIN on $SERVER (config: $CONFIG_WIN). Password stays hidden."
nohup wine "$TERMINAL_DIR/terminal64.exe" "/config:$CONFIG_WIN" \\
  >> "$DATA/logs/mt5.log" 2>&1 &
sleep 5
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started. It logs in by itself. Check /health wine_status.terminal_running."
else
  echo "ERROR: MT5 did not start. See $DATA/logs/mt5.log" >&2
  exit 1
fi''',
'''export WINEPREFIX DISPLAY="${DISPLAY:-:1}"
export WINEARCH="${WINEARCH:-win64}"
echo "Starting MT5 with login $LOGIN on $SERVER (config: $CONFIG_WIN). Password stays hidden."
# Clear the log on each start: old c0000135 lines must not look like the
# result of this start.
: > "$DATA/logs/mt5.log"
nohup wine "$TERMINAL_DIR/terminal64.exe" "/config:$CONFIG_WIN" \\
  > "$DATA/logs/mt5.log" 2>&1 &
# Wait for the real window, not just the process (proven ghost failure:
# terminal64.exe ran with no window). Up to 30s in total: at 25s we try
# xdotool windowactivate once, and if no MetaTrader window exists by 30s
# we fail with the log tail and stop the ghost process.
mt5_seen_window=""
if command -v xdotool >/dev/null 2>&1; then
  for _ in $(seq 1 30); do
    if DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' >/dev/null 2>&1; then
      mt5_seen_window=1
      break
    fi
    sleep 1
  done
  if [ -n "$mt5_seen_window" ] && [ "$_" -ge 25 ]; then
    DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' windowactivate >/dev/null 2>&1 || true
  fi
  if [ -z "$mt5_seen_window" ]; then
    echo "ERROR: MT5 started no window in 30s (no ghost process left running). Last log lines:" >&2
    tail -n 30 "$DATA/logs/mt5.log" >&2 || true
    pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
    exit 1
  fi
  DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' windowactivate >/dev/null 2>&1 || true
fi
sleep 2
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started and its window is on $DISPLAY. It logs in by itself. Check /health wine_status.terminal_running."
else
  echo "ERROR: MT5 did not start. Last log lines:" >&2
  tail -n 30 "$DATA/logs/mt5.log" >&2 || true
  exit 1
fi''')])

# ---- start_mt5.sh: same window wait + clear log ----
edit("scripts/lightning/start_mt5.sh", [(
'''echo "Starting MT5 on $DISPLAY"
nohup wine "$TERMINAL" > "$ROOT/.data/logs/mt5.log" 2>&1 &
sleep 5
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started. It is visible in the VNC desktop."
else
  echo "MT5 did not start. See $ROOT/.data/logs/mt5.log" >&2
  exit 1
fi''',
'''export WINEARCH="${WINEARCH:-win64}"
echo "Starting MT5 on $DISPLAY"
# Clear the log on each start, so old c0000135 lines never masquerade as
# this start's result.
: > "$ROOT/.data/logs/mt5.log"
nohup wine "$TERMINAL" > "$ROOT/.data/logs/mt5.log" 2>&1 &
# Wait for the real window, not just the process (proven ghost failure).
# Up to 30s total; windowactivate once it is found (and again at 25s if
# it only just appeared). No window by 30s = fail with the log tail and
# stop the ghost process.
if command -v xdotool >/dev/null 2>&1; then
  mt5_seen_window=""
  for _ in $(seq 1 30); do
    if DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' >/dev/null 2>&1; then
      mt5_seen_window=1
      break
    fi
    sleep 1
  done
  if [ -z "$mt5_seen_window" ]; then
    echo "ERROR: MT5 started no window in 30s on $DISPLAY. Last log lines:" >&2
    tail -n 30 "$ROOT/.data/logs/mt5.log" >&2 || true
    pkill -f 'terminal64.exe' >/dev/null 2>&1 || true
    exit 1
  fi
  DISPLAY="$DISPLAY" xdotool search --all --name 'MetaTrader' windowactivate >/dev/null 2>&1 || true
else
  sleep 5
fi
if pgrep -f 'terminal64.exe' >/dev/null 2>&1; then
  echo "MT5 started. It is visible in the VNC desktop on $DISPLAY."
else
  echo "MT5 did not start. Last log lines:" >&2
  tail -n 30 "$ROOT/.data/logs/mt5.log" >&2 || true
  exit 1
fi''')])
print("all script edits ok")

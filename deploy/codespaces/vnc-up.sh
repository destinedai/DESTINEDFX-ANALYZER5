#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE="${DESTINEDFX_CODESPACES_STATE_DIR:-$HOME/.local/share/destinedfx-codespaces}"
RUNTIME="$STATE/runtime"
PASSWORD_FILE="$RUNTIME/vnc.pass"
DISPLAY_HELPER="$ROOT/deploy/codespaces/display_processes.py"
PROCESS_IDENTITY="$ROOT/deploy/codespaces/process_identity.py"
mkdir -p "$STATE" "$RUNTIME"
chmod 700 "$STATE" "$RUNTIME"

fail() { printf 'FAIL: %s\n' "$1" >&2; exit 1; }
write_pid() {
  local name="$1" pid="$2"
  [[ "$pid" =~ ^[0-9]+$ ]] || fail "invalid $name PID"
  printf '%s\n' "$pid" >"$RUNTIME/$name.pid"
  chmod 600 "$RUNTIME/$name.pid"
}
track_started_pid() {
  local pid="$1" expected="$2" record
  record="$RUNTIME/process-$pid.identity.json"
  python3 "$PROCESS_IDENTITY" capture --pid "$pid" --record "$record" \
    --expected-uid "$EUID" --expected-fragment "$expected" || fail "could not record exact identity for $expected"
  if [[ -f "$RUNTIME/pids" ]] && ! grep -Fqx "$pid|${record##*/}" "$RUNTIME/pids"; then
    printf '%s|%s\n' "$pid" "${record##*/}" >>"$RUNTIME/pids"
    chmod 600 "$RUNTIME/pids"
  fi
}
stop_recorded() {
  local file="$1" expected="$2" pid record
  [[ -s "$file" ]] || return 0
  pid="$(cat "$file" 2>/dev/null || true)"
  [[ "$pid" =~ ^[0-9]+$ && -n "$expected" ]] || fail "invalid recorded PID for $expected"
  record="$RUNTIME/process-$pid.identity.json"
  [[ -s "$record" ]] || fail "missing full process identity for $expected; process left untouched"
  python3 "$PROCESS_IDENTITY" stop --record "$record" --timeout 5 || fail "could not safely stop $expected"
  rm -f "$file"
}
wait_alive() {
  local name="$1" file="$2" expected="$3" pid record
  for _ in {1..30}; do
    if [[ -s "$file" ]]; then
      pid="$(cat "$file" 2>/dev/null || true)"
      if [[ "$pid" =~ ^[0-9]+$ ]]; then
        if [[ "$expected" == "Xvfb :99" ]]; then
          if [[ -s "$RUNTIME/process-$pid.identity.json" ]]; then
            python3 "$PROCESS_IDENTITY" verify --record "$RUNTIME/process-$pid.identity.json" >/dev/null 2>&1 && return 0
          else
            python3 "$DISPLAY_HELPER" check-xvfb "$pid" >/dev/null 2>&1 && return 0
          fi
        else
          record="$RUNTIME/process-$pid.identity.json"
          python3 "$PROCESS_IDENTITY" verify --record "$record" >/dev/null 2>&1 && return 0
        fi
      fi
    fi
    sleep 0.2
  done
  fail "$name did not remain running with its recorded PID/start-time/UID/executable/argv identity"
}
wait_port() {
  local port="$1"
  for _ in {1..30}; do
    if python3 - "$port" <<'PY'
import socket, sys
try:
    with socket.create_connection(("127.0.0.1", int(sys.argv[1])), timeout=0.5):
        pass
except OSError:
    raise SystemExit(1)
PY
    then
      return 0
    fi
    sleep 0.2
  done
  fail "loopback port $port did not become ready"
}
require_port_free() {
  local port="$1"
  python3 - "$port" <<'PY' || exit 1
import socket, sys
port = int(sys.argv[1])
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
try:
    sock.bind(("127.0.0.1", port))
except OSError as exc:
    print(f"FAIL: port {port} is occupied by an untracked or unrelated listener: {exc}", file=sys.stderr)
    raise SystemExit(1)
finally:
    sock.close()
PY
}

[[ -x "$(command -v Xvfb || true)" ]] || fail 'Xvfb is missing'
[[ -x "$(command -v x11vnc || true)" ]] || fail 'x11vnc is missing'
[[ -x "$(command -v websockify || true)" ]] || fail 'websockify is missing'
[[ -f "$DISPLAY_HELPER" ]] || fail 'display process identity helper is missing'

if [[ ! -s "$PASSWORD_FILE" ]]; then
  umask 077
  if [[ -n "${DESTINEDFX_VNC_PASSWORD:-}" ]]; then
    printf '%s\n' "$DESTINEDFX_VNC_PASSWORD" >"$PASSWORD_FILE"
  else
    python3 -c 'import secrets; print(secrets.token_urlsafe(24))' >"$PASSWORD_FILE"
  fi
fi
chmod 600 "$PASSWORD_FILE"
[[ "$(stat -c '%a' "$PASSWORD_FILE")" == 600 ]] || fail 'VNC password file permissions are not private'

# Xvfb has exactly one owner: this script. A pre-existing display is adopted
# only after executable, effective UID, exact arguments, lock PID and socket
# ownership all agree. Adopted displays are never stopped by our cleanup.
mapfile -t XVFB_PIDS < <(pgrep -f '^Xvfb :99 ' || true)
if (( ${#XVFB_PIDS[@]} > 1 )); then
  fail 'multiple Xvfb :99 processes found; refusing ambiguous display ownership'
elif (( ${#XVFB_PIDS[@]} == 1 )); then
  XVFB_PID="${XVFB_PIDS[0]}"
  python3 "$DISPLAY_HELPER" check-xvfb "$XVFB_PID" || fail 'pre-existing Xvfb cannot be safely adopted'
  # Preserve ownership across repeated invocations. A process started by this
  # service must not become "adopted" merely because it is still running.
  prior_ownership="$(cat "$RUNTIME/xvfb.ownership" 2>/dev/null || true)"
  prior_pid="$(cat "$RUNTIME/xvfb.pid" 2>/dev/null || true)"
  # A "started" record whose PID is dead belongs to an Xvfb that no longer exists
  # (Codespace/container restart). The live display has just passed check-xvfb,
  # so adopt it as borrowed: it is never stopped by our cleanup. A record whose
  # PID is still alive but differs from the live display stays a hard failure.
  if [[ "$prior_ownership" == started && "$prior_pid" =~ ^[0-9]+$ && "$prior_pid" != "$XVFB_PID" ]] && ! [[ -d "/proc/$prior_pid" ]]; then
    printf 'WARN: stale Xvfb ownership record (PID %s is gone); adopting verified live Xvfb PID %s as borrowed.\n' "$prior_pid" "$XVFB_PID" >&2
    prior_ownership=stale
  fi
  if [[ "$prior_ownership" == started ]]; then
    [[ "$prior_pid" == "$XVFB_PID" ]] || fail 'previously owned Xvfb PID changed; refusing to silently reclassify display ownership'
    [[ -s "$RUNTIME/process-$XVFB_PID.identity.json" ]] && python3 "$PROCESS_IDENTITY" verify --record "$RUNTIME/process-$XVFB_PID.identity.json" >/dev/null || fail 'previously owned Xvfb lacks a matching complete process identity record; refusing ownership reclassification'
    printf 'started\n' >"$RUNTIME/xvfb.ownership"
  else
    printf 'adopted\n' >"$RUNTIME/xvfb.ownership"
  fi
  write_pid xvfb "$XVFB_PID"
  chmod 600 "$RUNTIME/xvfb.ownership"
else
  if [[ -e /tmp/.X11-unix/X99 || -e /tmp/.X99-lock ]]; then
    fail 'stale or foreign X display socket/lock exists without a matching Xvfb process; refusing to remove it'
  fi
  Xvfb :99 -screen 0 1280x800x24 -nolisten tcp >>"$RUNTIME/xvfb.log" 2>&1 &
  XVFB_PID="$!"
  write_pid xvfb "$XVFB_PID"
  printf 'started\n' >"$RUNTIME/xvfb.ownership"
  chmod 600 "$RUNTIME/xvfb.ownership"
  track_started_pid "$XVFB_PID" "Xvfb :99"
  for _ in {1..30}; do
    if kill -0 "$XVFB_PID" 2>/dev/null && python3 "$DISPLAY_HELPER" check-xvfb "$XVFB_PID" >/dev/null 2>&1; then
      break
    fi
    sleep 0.2
  done
  python3 "$DISPLAY_HELPER" check-xvfb "$XVFB_PID" || fail 'new Xvfb failed its process/lock/socket identity check'
fi
export DISPLAY=:99
wait_alive Xvfb "$RUNTIME/xvfb.pid" "Xvfb :99"

# Replace only the old unauthenticated DestinedFX VNC daemons. Unknown
# listeners are never killed: their ports are checked and startup fails closed.
stop_recorded "$RUNTIME/x11vnc.pid" "x11vnc"
stop_recorded "$RUNTIME/novnc.pid" "websockify"
python3 "$DISPLAY_HELPER" cleanup-legacy || fail 'legacy VNC process recovery was not safe'
# A prior host generation may have exited after spawning the authenticated
# x11vnc daemon but before its identity record was committed. Retire only the
# exact DestinedFX command using this runtime's private password file and pidfd.
python3 "$DISPLAY_HELPER" cleanup-managed-x11vnc --password-file "$PASSWORD_FILE" \
  || fail 'orphaned authenticated DestinedFX x11vnc recovery was not safe'
python3 "$DISPLAY_HELPER" cleanup-managed-websockify \
  || fail 'orphaned loopback DestinedFX websockify recovery was not safe'
require_port_free 5900
require_port_free 6080

x11vnc -display :99 -localhost -forever -shared -repeat -noxdamage -noxfixes -noxrecord \
  -wait 5 -defer 5 -passwdfile "$PASSWORD_FILE" -rfbport 5900 \
  >>"$RUNTIME/x11vnc.log" 2>&1 &
X11VNC_PID="$!"
write_pid x11vnc "$X11VNC_PID"
track_started_pid "$X11VNC_PID" "x11vnc"
websockify --web=/usr/share/novnc --heartbeat=30 --idle-timeout=0 \
  127.0.0.1:6080 127.0.0.1:5900 >>"$RUNTIME/novnc.log" 2>&1 &
NOVNC_PID="$!"
write_pid novnc "$NOVNC_PID"
track_started_pid "$NOVNC_PID" "websockify"

wait_alive Xvfb "$RUNTIME/xvfb.pid" "Xvfb :99"
wait_alive x11vnc "$RUNTIME/x11vnc.pid" "x11vnc"
wait_alive novnc "$RUNTIME/novnc.pid" "websockify"
wait_port 5900
wait_port 6080
python3 "$ROOT/deploy/codespaces/vnc-selfcheck.py" || fail 'VNC local RFB password authentication or loopback self-check failed'
printf 'PASS: RFB VNC password authentication handshake verified; VNC/noVNC listeners are loopback-only. MT5 terminal startup remains a separate check.\n'

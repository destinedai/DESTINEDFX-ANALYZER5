#!/usr/bin/env bash
# Attach x11vnc + noVNC to the EXISTING display :1.
# Never starts a second X, never kills X/MT5, never starts MT5, never prints a password.
#   XDG_RUNTIME_DIR=/tmp/runtime-1000 ./scripts/lightning/attach_vnc.sh
set -uo pipefail
# shellcheck source=/dev/null
. "$(dirname "$(readlink -f "$0")")/common.sh"

VNC_DISPLAY="${VNC_DISPLAY:-:1}"
VNC_PORT="${VNC_PORT:-5901}"
NOVNC_PORT="${NOVNC_PORT:-6080}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-$(id -u)}"
mkdir -p "$XDG_RUNTIME_DIR" "$SECRETS" "$LOGS" "$RUN"
chmod 700 "$XDG_RUNTIME_DIR" "$SECRETS" 2>/dev/null || true

if ! command -v xdpyinfo >/dev/null 2>&1; then
  echo "ERROR: xdpyinfo is missing; cannot prove display $VNC_DISPLAY is alive." >&2
  echo "Use Lightning Dashboard > Desktop. Do not start a second X on :1." >&2
  exit 1
fi
if ! xdpyinfo -display "$VNC_DISPLAY" >/dev/null 2>&1; then
  echo "ERROR: display $VNC_DISPLAY is not alive. No attach attempted." >&2
  echo "Use Lightning Dashboard > Desktop. Do not start a second X on :1." >&2
  exit 1
fi
if ! command -v x11vnc >/dev/null 2>&1; then
  if pgrep -f "Xvnc $VNC_DISPLAY" >/dev/null 2>&1; then
    echo "Xvnc already serves display $VNC_DISPLAY on port $VNC_PORT; x11vnc attach not needed."
    exit 0
  fi
  echo "ERROR: x11vnc is missing. Install once, then rerun:" >&2
  echo "  sudo apt-get update -y && sudo apt-get install -y x11vnc" >&2
  echo "Alternative: Lightning Dashboard > Desktop." >&2
  exit 1
fi
if ! command -v websockify >/dev/null 2>&1; then
  echo "ERROR: websockify is missing. Install once, then rerun:" >&2
  echo "  sudo apt-get update -y && sudo apt-get install -y novnc websockify" >&2
  echo "Alternative: Lightning Dashboard > Desktop." >&2
  exit 1
fi
NOVNC_WEB=""
for candidate in /usr/share/novnc /usr/share/novnc/www /usr/local/share/novnc; do
  if [ -d "$candidate" ]; then NOVNC_WEB="$candidate"; break; fi
done
if [ -z "$NOVNC_WEB" ]; then
  echo "ERROR: noVNC web files are missing. Install: sudo apt-get install -y novnc" >&2
  echo "Alternative: Lightning Dashboard > Desktop." >&2
  exit 1
fi

# Keep the existing password if present. Never echo it.
PASSWORD_FILE="$SECRETS/vnc_password"
if [ -n "${VNC_PASSWORD:-}" ]; then
  printf '%s' "$VNC_PASSWORD" > "$PASSWORD_FILE"
elif [ ! -s "$PASSWORD_FILE" ]; then
  python3 -c 'import secrets; print(secrets.token_urlsafe(9))' > "$PASSWORD_FILE"
fi
chmod 600 "$PASSWORD_FILE"
mkdir -p "$HOME/.vnc"
if command -v vncpasswd >/dev/null 2>&1; then
  if ! vncpasswd -f < "$PASSWORD_FILE" > "$HOME/.vnc/passwd" 2>/dev/null; then
    echo "ERROR: could not build the VNC password file." >&2
    exit 1
  fi
else
  if ! printf '%s\n' "$(cat "$PASSWORD_FILE")" | x11vnc -storepasswd "$HOME/.vnc/passwd" >/dev/null 2>&1; then
    echo "ERROR: could not build the VNC password file (x11vnc -storepasswd failed)." >&2
    exit 1
  fi
fi
chmod 600 "$HOME/.vnc/passwd"

# Replace only old x11vnc/websockify. Never touch X, Xvfb, or terminal64.exe.
for pat in "x11vnc .*${VNC_DISPLAY}" "websockify .*${NOVNC_PORT}"; do
  for pid in $(pgrep -f "$pat" 2>/dev/null || true); do
    [ "$pid" = "$$" ] && continue
    kill "$pid" 2>/dev/null || true
  done
done
sleep 1

nohup x11vnc -display "$VNC_DISPLAY" -auth "$HOME/.Xauthority" -rfbport "$VNC_PORT" \
  -localhost -forever -shared -rfbauth "$HOME/.vnc/passwd" \
  -noxdamage -repeat > "$LOGS/x11vnc.log" 2>&1 &
X11VNC_PID=$!
write_pid vnc "$X11VNC_PID"

nohup websockify --web="$NOVNC_WEB" "$NOVNC_PORT" "127.0.0.1:$VNC_PORT" \
  > "$LOGS/novnc.log" 2>&1 &
write_pid novnc $!

READY=0
for _ in $(seq 1 10); do
  if ! kill -0 "$X11VNC_PID" 2>/dev/null; then
    echo "ERROR: x11vnc exited; see $LOGS/x11vnc.log" >&2
    tail -n 20 "$LOGS/x11vnc.log" >&2 || true
    exit 1
  fi
  if curl -fsS -m 2 "http://127.0.0.1:$NOVNC_PORT/vnc.html" >/dev/null 2>&1; then
    READY=1
    break
  fi
  sleep 1
done
if [ "$READY" != "1" ]; then
  echo "ERROR: noVNC did not answer on 127.0.0.1:$NOVNC_PORT; see $LOGS/novnc.log" >&2
  tail -n 20 "$LOGS/novnc.log" >&2 || true
  exit 1
fi

# Derive the public 6080 link only from real env. Never guess a host.
DIRECT="${NOVNC_PUBLIC_URL:-}"
# Prefer the platform web-ui proxy while the direct 6080 host is in maintenance.
if [ -z "$DIRECT" ] && [ -n "${VSCODE_PROXY_URI:-}" ]; then
  PROXY="${VSCODE_PROXY_URI//'{{port}}'/$NOVNC_PORT}"
  case "$PROXY" in
    *\?*) DIRECT="${PROXY%%\?*}/vnc.html?autoconnect=1&resize=scale&port=${NOVNC_PORT}" ;;
    *) DIRECT="${PROXY%/}/vnc.html?autoconnect=1&resize=scale" ;;
  esac
fi
if [ -z "$DIRECT" ] && [ -n "${LIGHTNING_CLOUDSPACE_HOST:-}" ]; then
  SHORT="${LIGHTNING_CLOUDSPACE_HOST%%.*}"
  DIRECT="https://${NOVNC_PORT}-${SHORT}.studios.litng.ai/vnc.html?autoconnect=1&resize=scale"
fi

echo "VNC display:     $VNC_DISPLAY (existing; not restarted)"
echo "VNC local:       vnc://127.0.0.1:$VNC_PORT"
echo "noVNC local:     http://127.0.0.1:$NOVNC_PORT/vnc.html?autoconnect=1&resize=scale"
if [ -n "$DIRECT" ] && public_url_resolves "$DIRECT"; then
  echo "noVNC public:    $DIRECT"
else
  echo "noVNC public:    NOT VERIFIED. Use Lightning Dashboard > Desktop,"
  echo "                 or set NOVNC_PUBLIC_URL to the exact 6080 URL."
fi
echo "VNC password:    $PASSWORD_FILE (mode 600; value not printed)"
echo "XDG_RUNTIME_DIR: $XDG_RUNTIME_DIR"
echo "MT5 was not started, stopped, or restarted."

#!/usr/bin/env bash
# Start VNC on :1 (port 5901) and noVNC on port 6080.
#   ./scripts/lightning/start_vnc.sh
# VNC_PASSWORD: optional. If it is not set, a password is generated, saved in
# .data/secrets/vnc_password (mode 600) and printed once.
set -uo pipefail

cd "$(dirname "$(readlink -f "$0")")/../.."
ROOT="$(pwd)"
DATA="$ROOT/.data"
SECRETS="$DATA/secrets"
VNC_DISPLAY="${VNC_DISPLAY:-:1}"
VNC_PORT="${VNC_PORT:-5901}"
NOVNC_PORT="${NOVNC_PORT:-6080}"
XSTARTUP="$DATA/vnc/xstartup"

mkdir -p "$DATA/vnc" "$DATA/logs" "$SECRETS"
chmod 700 "$SECRETS" 2>/dev/null || true

# If :1 is already alive (Xvfb/TigerVNC), attaching x11vnc is the only safe
# action. Never call vncserver -kill or remove the X lock here.
if command -v xdpyinfo >/dev/null 2>&1 && xdpyinfo -display "$VNC_DISPLAY" >/dev/null 2>&1; then
  echo "Existing X display $VNC_DISPLAY is alive; attaching x11vnc instead of starting a second X."
  exec env VNC_DISPLAY="$VNC_DISPLAY" VNC_PORT="$VNC_PORT" NOVNC_PORT="$NOVNC_PORT" \
    "$ROOT/scripts/lightning/attach_vnc.sh"
fi

if ! command -v vncserver >/dev/null 2>&1; then
  echo "ERROR: vncserver is missing. Run ./scripts/lightning/setup_vnc.sh first." >&2
  exit 1
fi
if [ ! -x "$XSTARTUP" ]; then
  echo "ERROR: $XSTARTUP is missing. Run ./scripts/lightning/setup_vnc.sh first." >&2
  exit 1
fi

PASSWORD_FILE="$SECRETS/vnc_password"
PASSWORD=""
GENERATED=0
if [ -n "${VNC_PASSWORD:-}" ]; then
  PASSWORD="$VNC_PASSWORD"
  printf '%s' "$PASSWORD" > "$PASSWORD_FILE"
elif [ -s "$PASSWORD_FILE" ]; then
  PASSWORD="$(cat "$PASSWORD_FILE")"
else
  PASSWORD="$(python3 -c 'import secrets; print(secrets.token_urlsafe(9))')"
  printf '%s' "$PASSWORD" > "$PASSWORD_FILE"
  GENERATED=1
fi
chmod 600 "$PASSWORD_FILE"

# TigerVNC reads ~/.vnc/passwd, which holds an obfuscated form only.
mkdir -p "$HOME/.vnc"
printf '%s\n' "$PASSWORD" | vncpasswd -f > "$HOME/.vnc/passwd"
chmod 600 "$HOME/.vnc/passwd"

# Stop an old session on this display, then start a clean one.
vncserver -kill "$VNC_DISPLAY" >/dev/null 2>&1 || true
rm -f "/tmp/.X${VNC_DISPLAY#:}-lock" "/tmp/.X11-unix/X${VNC_DISPLAY#:}" 2>/dev/null || true
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/runtime-$(id -u)}"
mkdir -p "$XDG_RUNTIME_DIR"
chmod 700 "$XDG_RUNTIME_DIR"

vncserver "$VNC_DISPLAY" \
  -geometry "${VNC_GEOMETRY:-1600x900}" \
  -depth 24 \
  -localhost no \
  -xstartup "$XSTARTUP" \
  > "$DATA/logs/vnc.log" 2>&1 || {
    echo "ERROR: vncserver did not start. See $DATA/logs/vnc.log" >&2
    exit 1
  }

# noVNC gives a browser page. websockify speaks to the VNC port.
NOVNC_WEB=""
for candidate in /usr/share/novnc /usr/share/novnc/www /usr/local/share/novnc; do
  if [ -d "$candidate" ]; then NOVNC_WEB="$candidate"; break; fi
done
if command -v websockify >/dev/null 2>&1 && [ -n "$NOVNC_WEB" ]; then
  fuser -k "${NOVNC_PORT}/tcp" >/dev/null 2>&1 || true
  sleep 1
  nohup websockify --web="$NOVNC_WEB" "$NOVNC_PORT" "localhost:${VNC_PORT}" \
    > "$DATA/logs/novnc.log" 2>&1 &
  sleep 1
else
  echo "WARNING: websockify or noVNC files are missing; only the VNC port will work." >&2
fi

VNC_PUBLIC="${VNC_PUBLIC_URL:-}"
NOVNC_PUBLIC="${NOVNC_PUBLIC_URL:-}"
BRIDGE_PUBLIC=""
if [ -s "$DATA/bridge_public_url.txt" ]; then
  BRIDGE_PUBLIC="$(tr -d ' \n' < "$DATA/bridge_public_url.txt")"
fi
if [ -n "$BRIDGE_PUBLIC" ] && [ -z "$NOVNC_PUBLIC" ]; then
  NOVNC_PUBLIC="${BRIDGE_PUBLIC%/}/vnc/vnc.html?autoconnect=1&resize=scale"
fi
if [ -z "$VNC_PUBLIC" ] && [ -n "$NOVNC_PUBLIC" ]; then
  VNC_PUBLIC="$NOVNC_PUBLIC"
fi

echo "VNC ready on display $VNC_DISPLAY (port $VNC_PORT)"
echo "VNC local:     vnc://localhost:$VNC_PORT"
echo "VNC public:    $VNC_PUBLIC"
echo "noVNC local:   http://localhost:$NOVNC_PORT/vnc.html?autoconnect=1&resize=scale"
echo "noVNC public:  $NOVNC_PUBLIC"
if [ "$GENERATED" = "1" ]; then
  echo "VNC password file: $PASSWORD_FILE (generated once, mode 600; value not printed)"
else
  echo "VNC password file: $PASSWORD_FILE (mode 600; value not printed)"
fi

# MT5 starts with the desktop by default. Set START_MT5=0 to skip it.
if [ "${START_MT5:-1}" = "1" ] && [ -x "$ROOT/scripts/lightning/start_mt5.sh" ]; then
  DISPLAY="$VNC_DISPLAY" "$ROOT/scripts/lightning/start_mt5.sh" || true
fi

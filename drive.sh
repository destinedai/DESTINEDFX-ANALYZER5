#!/usr/bin/env bash
# DESTINEDFX on Lightning AI Studio: one command, everything on.
#
#   ./drive.sh
#
# It sets up Python and the keys, starts the Bridge (8000), VNC (5901),
# noVNC (6080), Wine + MT5, auto-pairing, auto-wake and keepalive, finds the
# public URL by itself, and prints one READY line.
#
#   ./drive.sh stop     stop everything
#   ./drive.sh status   show state
#
# Optional switches:
#   SKIP_VNC=1   no desktop
#   SKIP_MT5=1   no Wine/MT5
#   SKIP_VENV=1  never make a venv; use the conda/system python
#   USE_CONDA=1  use the conda python on purpose
#   FORCE_SETUP=1 reinstall the desktop and MT5 packages
set -uo pipefail
cd "$(dirname "$(readlink -f "$0")")"
ROOT="$(pwd)"
# shellcheck source=/dev/null
. "$ROOT/scripts/lightning/common.sh"

case "${1:-start}" in
  stop) exec "$ROOT/stop_all_lightning.sh" ;;
  status) exec "$ROOT/status_lightning.sh" ;;
  start|"") ;;
  *) echo "Usage: ./drive.sh [start|stop|status]" >&2; exit 2 ;;
esac

# Lightning is the default host. Codespaces and a local box keep working.
MODE="local"
case "$ROOT" in /teamspace/*) MODE="lightning" ;; esac
if [ -n "${LIGHTNING_CLOUD_SPACE_ID:-}${LIGHTNING__STUDIO_URL:-}${TEAMSPACE:-}${STUDIOS:-}" ]; then
  MODE="lightning"
fi
if [ "${CODESPACES:-}" = "true" ] && [ "$MODE" != "lightning" ]; then MODE="codespaces"; fi

export AUTO_WAKE="${AUTO_WAKE:-true}"
export DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS="${DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS:-0}"
export AUTO_PAIRING="${AUTO_PAIRING:-true}"
export BRIDGE_HOST_PROFILE="${BRIDGE_HOST_PROFILE:-EPHEMERAL}"
export EXECUTION_STORAGE_DURABLE="${EXECUTION_STORAGE_DURABLE:-true}"
export ALLOW_LOCAL_HTTP="${ALLOW_LOCAL_HTTP:-true}"
export BRIDGE_TRUSTED_PROXIES="${BRIDGE_TRUSTED_PROXIES:-127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}"

step() { printf '\n== %s ==\n' "$*"; }
ok()   { printf '   ok: %s\n' "$*"; }
warn() { printf '   note: %s\n' "$*"; }

chmod +x "$ROOT/drive.sh" "$ROOT"/*.sh "$ROOT/scripts/lightning/"*.sh "$ROOT/scripts/lightning/"*.py 2>/dev/null || true

step "1/8 Python and keys (no venv)"
NEED_SETUP=1
if [ "${FORCE_SETUP:-0}" != "1" ] && [ -s "$DATA/setup.ok" ] && bridge_python_ready; then
  NEED_SETUP=0
fi
if [ "$NEED_SETUP" = "1" ]; then
  "$ROOT/lightning_setup.sh" || { echo "ERROR: setup failed." >&2; exit 1; }
fi
PYTHON_BIN="$(bridge_python || true)"
export PYTHON_BIN
bridge_python_ready || { echo "ERROR: the Bridge Python packages are missing." >&2; exit 1; }
ok "python ready: $PYTHON_BIN"

if [ "${SKIP_VNC:-0}" != "1" ]; then
  step "2/8 Desktop: VNC, XFCE, noVNC"
  if [ "${FORCE_SETUP:-0}" = "1" ] || ! command -v vncserver >/dev/null 2>&1; then
    "$ROOT/scripts/lightning/setup_vnc.sh" || warn "desktop packages did not install; the Bridge still runs"
  else
    ok "desktop packages already installed"
  fi
else
  step "2/8 Desktop skipped"
fi

if [ "${SKIP_MT5:-0}" != "1" ]; then
  step "3/8 Wine and MT5"
  if [ "${FORCE_SETUP:-0}" = "1" ] || ! command -v wine >/dev/null 2>&1 || \
     [ ! -f "${WINEPREFIX:-$HOME/.wine}/drive_c/Program Files/MetaTrader 5/terminal64.exe" ]; then
    "$ROOT/scripts/lightning/setup_wine_mt5.sh" || warn "MT5 setup did not finish; see .data/logs/mt5-install.log"
  else
    ok "Wine and MT5 already installed"
  fi
else
  step "3/8 MT5 skipped"
fi

step "4/8 Bridge on port $BRIDGE_PORT"
if start_bridge_bg; then
  ok "Bridge answers on $BRIDGE_PORT"
else
  echo "ERROR: the Bridge did not start. Last log lines:" >&2
  tail -n 20 "$LOGS/bridge.log" >&2 || true
  exit 1
fi

if [ "${SKIP_VNC:-0}" != "1" ]; then
  step "5/8 Desktop running: VNC $VNC_PORT, noVNC $NOVNC_PORT, MT5"
  start_vnc_bg
  touch "$RUN/vnc.started"
  for _ in $(seq 1 20); do
    ss -ltn 2>/dev/null | grep -q ":$NOVNC_PORT " && break
    sleep 1
  done
  if [ "${SKIP_MT5:-0}" != "1" ]; then
    start_mt5_bg
    touch "$RUN/mt5.started"
  fi
  ok "desktop started"
else
  step "5/8 Desktop skipped"
fi

step "6/8 Auto-pairing, auto-wake, keepalive"
start_autowake_bg
if ! pid_alive "$RUN/keepalive.pid"; then
  nohup "$ROOT/scripts/lightning/keepalive.sh" >> "$LOGS/keepalive.log" 2>&1 &
  write_pid keepalive $!
fi
ok "supervisors running"

step "7/8 Public URL and works check"
PUBLIC="$("$ROOT/scripts/lightning/detect_public_url.sh" --save 2>/dev/null || true)"
if [ -z "$PUBLIC" ] && [ -n "${LIGHTNING_CLOUD_SPACE_ID:-}" ]; then
  # The proxy can lag behind the Bridge. Use the documented shape as a guess.
  PUBLIC="https://${BRIDGE_PORT}-${LIGHTNING_CLOUD_SPACE_ID}.cloudspaces.litng.ai"
  save_public_url "$PUBLIC" || true
fi
if [ -n "$PUBLIC" ]; then
  ok "public URL: $PUBLIC"
else
  warn "public URL not detected yet; the studio proxy may still be starting"
fi

# Resume everything after a studio restart, without the user doing anything.
HOOK="[ -x $ROOT/on_studio_start.sh ] && $ROOT/on_studio_start.sh >/dev/null 2>&1 || true"
for rc in "$HOME/.bashrc" "$HOME/.studiorc"; do
  [ -f "$rc" ] || : > "$rc"
  grep -qF "on_studio_start.sh" "$rc" 2>/dev/null || printf '\n# DestinedFX: resume the Bridge after a studio start\n%s\n' "$HOOK" >> "$rc"
done

# The app needs the URL once. Print it in a form that is easy to move to the phone.
# Only port 8000 is public on Lightning, so the desktop goes through the
# Bridge itself: PUBLIC/vnc/...  (Option 1). The old 6080 public link is
# kept only as a note below.
if [ -n "$PUBLIC" ]; then
  NOVNC_PUBLIC="${PUBLIC%/}/vnc/vnc.html?autoconnect=1&resize=scale"
  NOVNC_DIRECT="$(printf '%s' "$PUBLIC" | sed "s#^https://${BRIDGE_PORT}-#https://${NOVNC_PORT}-#")/vnc.html?autoconnect=1&resize=scale"
else
  NOVNC_PUBLIC="http://localhost:${BRIDGE_PORT}/vnc/vnc.html?autoconnect=1&resize=scale"
  NOVNC_DIRECT=""
fi

# Step 8: prove the public links work, from the outside, like the user does.
# If the desktop link does not answer, fix it here: restart the local noVNC
# and the Bridge desktop proxy, wait, and check again. No Ports panel needed.
step "8/8 Works check: public Bridge and public desktop"
http_code() { curl -s -o /dev/null -w '%{http_code}' -m 10 "$1" 2>/dev/null || printf '000'; }
BRIDGE_CODE="000"
VNC_CODE="000"
if [ -n "$PUBLIC" ]; then
  for _ in 1 2 3 4 5 6; do
    BRIDGE_CODE="$(http_code "${PUBLIC%/}/health")"
    [ "$BRIDGE_CODE" = "200" ] && break
    sleep 2
  done
  if [ "$BRIDGE_CODE" = "200" ]; then
    ok "public Bridge works: $PUBLIC/health -> 200"
  else
    warn "public Bridge not answering yet ($BRIDGE_CODE). Local health: $(bridge_health | head -c 120)"
  fi

  if [ "${SKIP_VNC:-0}" != "1" ]; then
    for _ in 1 2 3 4 5 6; do
      VNC_CODE="$(http_code "${PUBLIC%/}/vnc/vnc.html?autoconnect=1&resize=scale")"
      [ "$VNC_CODE" = "200" ] && break
      sleep 2
    done
    if [ "$VNC_CODE" != "200" ]; then
      echo "   VNC NOT PUBLIC ($VNC_CODE). Fixing now, no Ports panel needed..."
      # Fix 1: local noVNC down -> start it again.
      start_vnc_bg
      # Fix 2: the 6080-only public link is not exposed on this studio ->
      # the Bridge proxy on port 8000 is the public path, so restart only
      # the Bridge if its /vnc/status is not ok.
      VNC_HEALTH="$(curl -s -m 5 "http://127.0.0.1:$BRIDGE_PORT/vnc/status" 2>/dev/null || true)"
      case "$VNC_HEALTH" in
        *'"reachable":true'*) : ;;  # local noVNC answers; the Bridge proxy is fine
        *)
          pkill -f 'uvicorn bridge.app:app' >/dev/null 2>&1 || true
          sleep 2
          start_bridge_bg || warn "Bridge restart did not finish; see $LOGS/bridge.log"
          ;;
      esac
      for _ in 1 2 3 4 5 6; do
        sleep 2
        VNC_CODE="$(http_code "${PUBLIC%/}/vnc/vnc.html?autoconnect=1&resize=scale")"
        [ "$VNC_CODE" = "200" ] && break
      done
    fi
    if [ "$VNC_CODE" = "200" ]; then
      ok "public desktop works: $PUBLIC/vnc/vnc.html -> 200 (same link as the Bridge)"
    else
      warn "VNC NOT PUBLIC after auto-fix ($VNC_CODE). Local noVNC: http://localhost:$NOVNC_PORT/vnc.html | logs: $LOGS/vnc.log $LOGS/novnc.log"
    fi
    if [ -n "$NOVNC_DIRECT" ]; then
      DIRECT_CODE="$(http_code "$NOVNC_DIRECT")"
      if [ "$DIRECT_CODE" = "200" ]; then
        ok "old 6080 public link also works: $NOVNC_DIRECT"
      else
        warn "old 6080 public link is not exposed on this studio ($DIRECT_CODE). Use the Bridge link above instead; no Ports panel needed."
      fi
    fi
  fi
else
  warn "works check skipped: no public URL yet"
fi

if [ -n "$PUBLIC" ]; then
  APP_LINK="destinedfx://bridge?url=${PUBLIC}"
  printf '%s\n' "$APP_LINK" > "$DATA/bridge_link.txt"
  chmod 600 "$DATA/bridge_link.txt" 2>/dev/null || true
fi

printf '\n'
printf 'READY — Open this link: %s · App: open DestinedFX, tap Bot, it auto-connects.\n' "$NOVNC_PUBLIC"
if [ -n "${NOVNC_DIRECT:-}" ]; then
  printf 'Old 6080 link (works only if this studio exposes port 6080): %s\n' "$NOVNC_DIRECT"
fi
if [ -n "${APP_LINK:-}" ]; then
  printf 'First time only: send this link to the phone and tap it once — %s\n' "$APP_LINK"
fi
# Broker login state, in plain words. The password itself is never printed.
if [ "${SKIP_MT5:-0}" != "1" ]; then
  if [ -n "${MT5_LOGIN:-}" ] && [ -n "${MT5_SERVER:-}" ] && [ -n "${MT5_PASSWORD:-}" ]; then
    printf 'MT5 broker login: set for login %s on %s. MT5 logs in by itself; no VNC click needed.\n' "$MT5_LOGIN" "$MT5_SERVER"
  else
    printf 'MT5 broker login: not set yet. To log in with no VNC click, set MT5_LOGIN, MT5_SERVER, MT5_PASSWORD, then run ./drive.sh again.\n'
  fi
fi
